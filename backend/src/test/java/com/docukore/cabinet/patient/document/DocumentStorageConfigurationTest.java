package com.docukore.cabinet.patient.document;

import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.configuration.ApplicationEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

/** Verifies deployment-selected document storage and fail-closed HOSTED configuration. */
class DocumentStorageConfigurationTest
{
    /** Isolated configuration fixture directories. */
    @TempDir
    Path temporary;

    @Test
    void localSelectsProtectedFilesystemWithSharedOwnership()
    {
        var properties = new DocumentStorageProperties(new DocumentStorageProperties.Local(
            temporary.resolve("originals")), null, temporary.resolve("scratch"));
        var configuration = new DocumentStorageConfiguration();
        var ownership = configuration.documentWriterOwnership(properties);
        var storage = configuration.originalDocumentStorage(properties,
            new DeploymentProperties(DeploymentProperties.Mode.LOCAL), ownership);
        assertInstanceOf(FilesystemOriginalDocumentStorage.class, storage);
        assertEquals(configuration.documentWriterOwnership(properties).ownerId(),
            storage.prepare(UUID.randomUUID(), UUID.randomUUID()).ownerId());
    }

    @Test
    void localPdfSurvivesAdapterRecreationWithoutS3() throws IOException
    {
        Path originals = temporary.resolve("documents");
        Path scratch = temporary.resolve("document-scratch");
        var properties = new DocumentStorageProperties(new DocumentStorageProperties.Local(originals),
            new DocumentStorageProperties.S3("fictional-private", "us-west-004", "", null, null, null), scratch);
        var local = new DeploymentProperties(DeploymentProperties.Mode.LOCAL);
        var configuration = new DocumentStorageConfiguration();
        byte[] pdf = DocumentTestFiles.pdf(false);
        try (var s3 = mockStatic(S3Client.class))
        {
            var storage = configuration.originalDocumentStorage(properties, local,
                configuration.documentWriterOwnership(properties));
            assertInstanceOf(FilesystemOriginalDocumentStorage.class, storage);
            assertPrivateDirectory(originals);
            assertPrivateDirectory(scratch);
            var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
            OriginalDocumentStorage.Receipt receipt;
            Path stagedFile;
            try (var staged = storage.stage(new ByteArrayInputStream(pdf), candidate, null))
            {
                assertEquals("application/pdf", staged.mediaType());
                stagedFile = staged.path();
                receipt = storage.publish(candidate, staged);
                assertTrue(Files.isSameFile(stagedFile, originals.resolve(receipt.key())));
            }
            assertFalse(Files.exists(stagedFile));
            var reopenedOwnership = configuration.documentWriterOwnership(properties);
            assertEquals(candidate.ownerId(), reopenedOwnership.ownerId());
            var reopened = configuration.originalDocumentStorage(properties, local, reopenedOwnership);
            try (var download = reopened.open(receipt, 0, pdf.length))
            {
                assertArrayEquals(pdf, download.readAllBytes());
            }
            s3.verifyNoInteractions();
        }
    }

    private static void assertPrivateDirectory(Path directory) throws IOException
    {
        assertTrue(Files.isDirectory(directory));
        var posix = Files.getFileAttributeView(directory, PosixFileAttributeView.class);
        if (posix != null)
        {
            assertEquals(PosixFilePermissions.fromString("rwx------"), posix.readAttributes().permissions());
            return;
        }
        var acl = Files.getFileAttributeView(directory, AclFileAttributeView.class);
        assertNotNull(acl);
        var owner = acl.getOwner();
        var grants = acl.getAcl().stream().filter(entry -> entry.type() == AclEntryType.ALLOW).toList();
        assertFalse(grants.isEmpty());
        assertTrue(grants.stream().allMatch(entry -> entry.principal().equals(owner)));
    }

    @Test
    void hostedNeverFallsBackToLocalWhenS3OrExplicitScratchMissing()
    {
        var configuration = new DocumentStorageConfiguration();
        var mode = new DeploymentProperties(DeploymentProperties.Mode.HOSTED);
        for (var properties : new DocumentStorageProperties[]{
            new DocumentStorageProperties(new DocumentStorageProperties.Local(temporary), null,
                temporary.resolve("scratch")),
            new DocumentStorageProperties(null,
                new DocumentStorageProperties.S3("fictional", "eu-west-1", "", null, null, null), null)})
        {
            var ownership = configuration.documentWriterOwnership(properties);
            var storage = configuration.originalDocumentStorage(properties, mode, ownership);
            assertEquals(OriginalDocumentStorage.Provider.S3, storage.provider());
            var failure = assertThrows(DocumentStorageException.class,
                () -> storage.prepare(UUID.randomUUID(), UUID.randomUUID()));
            assertEquals(DocumentStorageException.Code.UNAVAILABLE, failure.code());
        }
    }

    @Test
    void explicitHostedCredentialsReachTheClientWithoutBeingPrinted()
    {
        var s3 = new DocumentStorageProperties.S3("fictional-private", "eu-west-1", "originals", null,
            "fictional-access", "fictional-secret");
        assertFalse(s3.toString().contains("fictional-access"));
        assertFalse(s3.toString().contains("fictional-secret"));
        try (var client = DocumentStorageConfiguration.s3ClientBuilder(s3).build())
        {
            var provider = assertInstanceOf(StaticCredentialsProvider.class,
                client.serviceClientConfiguration().credentialsProvider());
            var credentials = provider.resolveCredentials();
            assertTrue("fictional-access".equals(credentials.accessKeyId()));
            assertTrue("fictional-secret".equals(credentials.secretAccessKey()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "https://objects.example.invalid"})
    void hostedClientUsesChecksumsOnlyWhenRequired(String endpoint)
    {
        var settings = hostedSettings("eu-west-1", endpoint);
        try (var client = DocumentStorageConfiguration.s3ClientBuilder(settings).build())
        {
            var configuration = client.serviceClientConfiguration();
            assertAll(
                () -> assertEquals(RequestChecksumCalculation.WHEN_REQUIRED,
                    configuration.requestChecksumCalculation()),
                () -> assertEquals(ResponseChecksumValidation.WHEN_REQUIRED,
                    configuration.responseChecksumValidation()));
        }
    }

    @Test
    void hostedClientLimitsTheWholeApiCallAndEachAttempt()
    {
        var settings = hostedSettings("eu-west-1", "");
        try (var client = DocumentStorageConfiguration.s3ClientBuilder(settings).build())
        {
            var overrides = client.serviceClientConfiguration().overrideConfiguration();
            assertAll(
                () -> assertEquals(Optional.of(Duration.ofMinutes(20)), overrides.apiCallTimeout()),
                () -> assertEquals(Optional.of(Duration.ofMinutes(5)), overrides.apiCallAttemptTimeout()));
        }
    }

    @Test
    void preDispatchFaultFixtureKeepsTheProductionClientOverrides() throws IOException
    {
        try (var fixture = new S3DelayedMutationFixture("CREATE");
             var client = fixture.failBeforeSigning("CreateMultipartUploadRequest"))
        {
            var overrides = client.serviceClientConfiguration().overrideConfiguration();
            assertEquals(Optional.of(Duration.ofMinutes(20)), overrides.apiCallTimeout());
            assertTrue(overrides.executionInterceptors().stream()
                .anyMatch(S3DispatchWitness.Interceptor.class::isInstance));
        }
    }

    @Test
    void configuredEndpointRoutesToTheExactHttpsHostWithoutContactingIt()
    {
        var settings = hostedSettings("us-west-004", "https://s3.us-west-004.example.invalid");
        try (var client = DocumentStorageConfiguration.s3ClientBuilder(settings).build())
        {
            var url = client.utilities().getUrl(request -> request.bucket(settings.bucket()).key("originals/probe"));
            assertEquals("https://s3.us-west-004.example.invalid/fictional-private/originals/probe",
                url.toExternalForm());
            assertEquals("us-west-004", client.serviceClientConfiguration().region().id());
        }
    }

    @Test
    void blankEndpointKeepsNormalAwsRouting()
    {
        var settings = hostedSettings("eu-west-1", " ");
        try (var client = DocumentStorageConfiguration.s3ClientBuilder(settings).build())
        {
            var url = client.utilities().getUrl(request -> request.bucket(settings.bucket()).key("originals/probe"));
            assertEquals("https://fictional-private.s3.eu-west-1.amazonaws.com/originals/probe", url.toExternalForm());
        }
    }

    @Test
    void unsafeEndpointIsRejectedRatherThanIgnoredOrEchoed()
    {
        for (String endpoint : new String[] {"http://objects.example.invalid", "objects.example.invalid",
            "https://user:fictional-secret@objects.example.invalid", "https://objects.example.invalid/bucket",
            "https://objects.example.invalid/?token=fictional-secret", "https://objects.example.invalid/#fragment",
            "https://not a host.invalid"})
        {
            var failure = assertThrows(BindException.class, () -> hostedSettings("us-west-004", endpoint));
            Throwable cause = failure;
            while (cause.getCause() != null)
            {
                cause = cause.getCause();
            }
            assertEquals("DOCUKORE_DOCUMENTS_S3_ENDPOINT must be an HTTPS service origin with no credentials, "
                + "bucket path, query or fragment.", cause.getMessage());
        }
    }

    private static DocumentStorageProperties.S3 hostedSettings(String region, String endpoint)
    {
        var values = Map.of("DOCUKORE_DOCUMENTS_S3_ENDPOINT", endpoint, "DOCUKORE_DOCUMENTS_S3_REGION", region,
            "DOCUKORE_DOCUMENTS_S3_BUCKET", "fictional-private", "DOCUKORE_DOCUMENTS_S3_access_key", "fictional-access",
            "DOCUKORE_DOCUMENTS_S3_secret_key", "fictional-secret");
        var environment = ApplicationEnvironment.resolve(values, new String[0], "hosted", null).environment();
        return Binder.get(environment).bind("docukore.documents.s3", DocumentStorageProperties.S3.class).get();
    }

    @Test
    void incompleteHostedCredentialsFailWithOnlyTheSettingNames()
    {
        for (String[] pair : new String[][] {{"fictional-access", null}, {" ", "fictional-secret"}})
        {
            var failure = assertThrows(IllegalArgumentException.class,
                () -> new DocumentStorageProperties.S3("fictional", "eu-west-1", "", null, pair[0], pair[1]));
            assertEquals("Set both DOCUKORE_DOCUMENTS_S3_access_key and DOCUKORE_DOCUMENTS_S3_secret_key or neither.",
                failure.getMessage());
        }
    }

    @Test
    void absentHostedCredentialsLeaveTheSdkDefaultChainUnresolved()
    {
        var s3 = new DocumentStorageProperties.S3("fictional-private", "eu-west-1", "", null, null, null);
        try (var client = DocumentStorageConfiguration.s3ClientBuilder(s3).build())
        {
            assertInstanceOf(DefaultCredentialsProvider.class,
                client.serviceClientConfiguration().credentialsProvider());
        }
    }

    @Test
    void configuredHostedUsesSdkAdapterWithoutNetworkCall()
    {
        var properties = new DocumentStorageProperties(null,
            new DocumentStorageProperties.S3("fictional-private", "eu-west-1", "originals", null, null, null),
            temporary.resolve("scratch"));
        var configuration = new DocumentStorageConfiguration();
        var ownership = configuration.documentWriterOwnership(properties);
        var storage = configuration.originalDocumentStorage(properties,
            new DeploymentProperties(DeploymentProperties.Mode.HOSTED), ownership);
        assertInstanceOf(S3OriginalDocumentStorage.class, storage);
        assertTrue(storage.prepare(UUID.randomUUID(), UUID.randomUUID()).key().startsWith("originals/"));
    }
}

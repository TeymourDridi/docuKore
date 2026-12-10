package com.docukore.cabinet.patient.document;

import com.docukore.identity.DeploymentProperties;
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

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Keeps HOSTED fail-closed while preserving unrelated application startup. */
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

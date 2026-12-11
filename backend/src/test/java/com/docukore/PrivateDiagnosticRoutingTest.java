package com.docukore;

import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.cabinet.patient.document.DocumentUploadValidator;
import com.docukore.cabinet.patient.document.S3OriginalDocumentStorage;
import com.docukore.infrastructure.configuration.ApplicationEnvironment;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.context.TestConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercise Boot's actual appenders, including an enabled ordinary application file; no database or network. */
@ExtendWith(OutputCaptureExtension.class)
class PrivateDiagnosticRoutingTest
{
    @ParameterizedTest
    @ValueSource(strings = {"local", "local-fictional", "test", "hosted"})
    void routesToActualDestinationsForTheSelectedEnvironment(String mode, CapturedOutput console) throws Exception
    {
        Path run = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "wp2-route-");
        Path destination = run.resolve("private");
        Path ordinary = run.resolve("application.log");
        String correlation = UUID.randomUUID().toString();
        String clinical = "fictional-histology-" + correlation;
        String sensitive = "fictional-credential-" + UUID.randomUUID();
        String row = "fictional-unknown-table-" + UUID.randomUUID();
        var app = new SpringApplication(LoggingOnly.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(Banner.Mode.OFF);
        boolean fictional = mode.equals("test") || mode.equals("local-fictional");
        if (mode.equals("hosted"))
        {
            var environment = ApplicationEnvironment.resolve(Map.of("DOCUKORE_DIAGNOSTICS_DIRECTORY",
                destination.toString()), new String[0], "hosted", null).environment();
            assertEquals(destination.toString(), environment.getProperty("docukore.diagnostics.directory"));
            app.setEnvironment(environment);
        }
        app.setAdditionalProfiles(mode.equals("local-fictional") ? "local" : mode);
        app.setDefaultProperties(Map.of("docukore.diagnostics.directory", destination.toString(),
            "docukore.diagnostics.fictional-data", Boolean.toString(!mode.equals("local")),
            "logging.file.name", ordinary.toString()));
        try (var context = app.run(); var ignored = MDC.putCloseable("requestId", correlation))
        {
            String excluded = "fictional-private-document.pdf";
            var client = mock(S3Client.class);
            var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals",
                run.resolve("scratch"), new DocumentUploadValidator());
            when(client.getObject(any(GetObjectRequest.class))).thenAnswer(call ->
            {
                throw fictionalProviderFailure(excluded);
            });
            var receipt = storage.prepare(UUID.randomUUID(), UUID.randomUUID()).receipt();
            assertThrows(DocumentStorageException.class, () -> storage.open(receipt, 0, 1));
            var log = LoggerFactory.getLogger("com.docukore.diagnostics.internal.audit");
            log.error("event=ROUTE_TEST stage=EXECUTE", new SQLException(clinical, "23514", 17));
            var rejected = new SQLException("password=" + sensitive);
            rejected.addSuppressed(new IllegalStateException("Authorization: Bearer " + sensitive));
            log.error("event=ROUTE_TEST stage=BIND", rejected);
            LoggerFactory.getLogger("org.hibernate.orm.jdbc.error").warn("Rejected unknown row: {}", row);
            LoggerFactory.getLogger(getClass()).warn("event=ORDINARY_TEST");
            Path file = destination.resolve("diagnostics.log");
            assertTrue(Files.isRegularFile(file), "Dedicated diagnostic file not created");
            String privateText = Files.readString(file);
            assertTrue(privateText.contains(clinical) && privateText.contains("java.sql.SQLException")
                && privateText.contains("at com.docukore.PrivateDiagnosticRoutingTest.")
                && privateText.contains("requestId=" + correlation));
            assertFalse(privateText.contains(sensitive));
            assertEquals(fictional, privateText.contains(row));
            assertFalse(privateText.contains("event=ORDINARY_TEST"));
            assertTrue(Files.isRegularFile(ordinary));
            String stdout = console.getOut();
            assertTrue(stdout.contains("event=ORDINARY_TEST"), "Ordinary console capture must be live");
            assertTrue(stdout.contains("java.sql.SQLException: " + clinical)
                && stdout.contains("at com.docukore.PrivateDiagnosticRoutingTest.")
                && stdout.contains("requestId=" + correlation));
            String document = onlyDocumentEvent(privateText, correlation);
            assertEquals(document, onlyDocumentEvent(stdout, correlation));
            assertTrue(document.contains("phase=GET_OBJECT") && document.contains("providerCode=AccessDenied"));
            assertTrue(document.contains("PrivateDiagnosticRoutingTest.fictionalProviderFailure"),
                "The original failure site must survive both encoders");
            assertFalse(privateText.contains(excluded) || stdout.contains(excluded) || stdout.contains(sensitive));
            assertEquals(fictional, stdout.contains(row));
            String ordinaryText = Files.readString(ordinary);
            assertTrue(ordinaryText.contains("event=ORDINARY_TEST"), "Ordinary file must be live");
            assertFalse(ordinaryText.contains("event=ROUTE_TEST") || ordinaryText.contains(clinical)
                || ordinaryText.contains("event=DOCUMENT_OPEN_FAILED") || ordinaryText.contains(excluded)
                || ordinaryText.contains(sensitive) || ordinaryText.contains(row));
            assertOwnerOnly(destination, true);
            assertOwnerOnly(file, false);
        }
    }

    private static S3Exception fictionalProviderFailure(String excluded)
    {
        return (S3Exception) S3Exception.builder().statusCode(403)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied").build()).message(excluded).build();
    }

    private static String onlyDocumentEvent(String output, String correlation)
    {
        String marker = "requestId=" + correlation + " event=DOCUMENT_OPEN_FAILED";
        int start = output.indexOf(marker);
        assertTrue(start >= 0, "Missing correlated document failure");
        assertEquals(start, output.lastIndexOf(marker), "Duplicate document event");
        return output.substring(start).split("\\R(?=\\d{4}-\\d{2}-\\d{2})", 2)[0].stripTrailing();
    }

    private static void assertOwnerOnly(Path path, boolean directory) throws Exception
    {
        if (Files.getFileAttributeView(path, PosixFileAttributeView.class) != null)
        {
            assertEquals(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"),
                Files.getPosixFilePermissions(path));
        } else
        {
            var acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
            var owner = path.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
            assertEquals(owner, acl.getOwner());
            assertTrue(acl.getAcl().stream().filter(e -> e.type() == AclEntryType.ALLOW)
                .allMatch(e -> owner.equals(e.principal())));
        }
    }

    /** No component scan or auto-configuration: this application exercises only the logging lifecycle. */
    @TestConfiguration(proxyBeanMethods = false)
    static class LoggingOnly
    {
    }
}

package com.docukore.cabinet.patient.document;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests original failure evidence without ever handing renderers a raw document throwable. */
class DocumentFailureProjectionTest
{
    /** Valid Java identifier as well as an opaque value: syntax checks alone cannot protect a frame. */
    private static final String HANDLE = "fictionalOpaqueHandle";
    /** None of these upstream values are source-code symbols. */
    private static final String EXCLUDED = "fictional-patient.pdf https://fictional.invalid/a?sig=secret /private/path"
        + " fictional-document-bytes password=fictional-credential";

    @Test
    void retainsOriginAcrossStorageCauseSuppressedAndSqlNextEdgesWithoutRenderingTheirData()
    {
        var provider = providerRefusal();
        var origin = java.util.Arrays.stream(provider.getStackTrace())
            .filter(frame -> frame.getMethodName().equals("providerRefusal")).findFirst().orElseThrow();
        provider.setStackTrace(new StackTraceElement[] {
            new StackTraceElement(origin.getClassName(), origin.getMethodName(), EXCLUDED, origin.getLineNumber()),
            new StackTraceElement(origin.getClassName(), HANDLE, HANDLE, 24),
            new StackTraceElement("software.amazon.awssdk." + HANDLE, "read", HANDLE, 25)
        });
        var transport = new IOException(EXCLUDED);
        provider.addSuppressed(transport);
        var driver = new SQLException(EXCLUDED, "23505", 17, provider);
        var next = new SQLException(EXCLUDED);
        driver.setNextException(next);
        next.addSuppressed(driver);
        var failure = new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE, driver);

        String projected = DocumentFailureProjection.render(failure);
        assertSame(driver, failure.originalFailure());
        assertNull(failure.getCause());
        assertTrue(projected.contains("Original: java.sql.SQLException"));
        assertTrue(projected.contains("Caused by: software.amazon.awssdk.services.s3.model.S3Exception"));
        assertTrue(projected.contains("Suppressed: java.io.IOException"));
        assertTrue(projected.contains("Next SQLException: java.sql.SQLException"));
        assertTrue(projected.contains("[already shown]"));
        assertTrue(projected.contains("DocumentFailureProjectionTest.providerRefusal:" + origin.getLineNumber()));
        assertTrue(projected.contains("serviceStatus=403 serviceCategory=ACCESS_DENIED providerCode=AccessDenied"));
        assertTrue(projected.contains("providerRequestIdHash=f4d2fa8f1907ba3ce0195c1fe2da3d05"));
        assertFalse(projected.contains("0123abcdef"));
        assertFalse(projected.contains(HANDLE));
        for (String excluded : EXCLUDED.split(" "))
        {
            assertFalse(projected.contains(excluded));
        }
        assertFalse(projected.contains(".java"));
    }

    @Test
    void translatedTransferIoRemainsPrivate()
    {
        var original = new IOException(EXCLUDED);
        var failure = DocumentStorageException.unavailable(original);
        assertSame(original, failure.originalFailure());
        assertNull(failure.getCause());
        assertFalse(DocumentFailureProjection.render(failure).contains(EXCLUDED));
    }

    private static S3Exception providerRefusal()
    {
        return (S3Exception) S3Exception.builder().statusCode(403).message(EXCLUDED).requestId("0123abcdef")
            .extendedRequestId(HANDLE).awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDenied")
                .errorMessage(EXCLUDED).build()).build();
    }
}

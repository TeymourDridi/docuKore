package com.docukore.cabinet.patient.document;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Checks upload diagnostics at the real adapter boundary without sending a request. */
class S3UploadDiagnosticsTest
{
    /** Synthetic private spool; never uses the installation. */
    @TempDir
    Path temporary;

    @ParameterizedTest
    @CsvSource({
        "STAGE,STAGING_UNAVAILABLE",
        "CREATE,ACCESS_DENIED serviceStatus=403 serviceCategory=ACCESS_DENIED providerCode=UNKNOWN "
            + "providerRequestIdHash=ABSENT extendedRequestIdHash=ABSENT",
        "UPLOAD_PART,CLIENT_FAILURE exceptionClass=IllegalStateException causeCategory=OTHER",
        "COMPLETE,INVALID_RESPONSE"
    })
    void failureRecordsOneSafePhaseAndKeepsPublicErrorGeneric(String phase, String code) throws Exception
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
            .thenReturn(CreateMultipartUploadResponse.builder().uploadId("fictional-private-handle").build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
            .thenReturn(UploadPartResponse.builder().eTag("fictional-etag").build());
        switch (phase)
        {
            case "STAGE" -> Files.createDirectories(temporary.resolve(candidate.ownerId().toString())
                .resolve(candidate.instanceId().toString()).resolve(candidate.attemptId().toString()));
            case "CREATE" -> when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(403).message("fictional-private-service-detail").build());
            case "UPLOAD_PART" -> when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                .thenThrow(new IllegalStateException("fictional-private-client-detail"));
            case "COMPLETE" -> when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenReturn(CompleteMultipartUploadResponse.builder().build());
            default -> throw new AssertionError("Unexpected test phase");
        }

        assertSafeFailure(storage, candidate, phase, code);
    }

    @ParameterizedTest
    @CsvSource({
        "400,EntityTooSmall,PART_TOO_SMALL,400,INVALID_REQUEST", "400,InvalidPart,PART_REJECTED,400,INVALID_REQUEST",
        "400,InvalidPartOrder,PART_ORDER_REJECTED,400,INVALID_REQUEST",
        "400,MalformedXML,MANIFEST_REJECTED,400,INVALID_REQUEST", "400,BadDigest,CHECKSUM_REJECTED,400,INVALID_REQUEST",
        "200,InvalidPart,PART_REJECTED,200,SERVICE_ERROR", "400,NotImplemented,FEATURE_UNSUPPORTED,400,INVALID_REQUEST",
        "501,,FEATURE_UNSUPPORTED,501,FEATURE_UNSUPPORTED", "501,NotImplemented,FEATURE_UNSUPPORTED,501,"
            + "FEATURE_UNSUPPORTED",
        "412,,PRECONDITION_FAILED,412,PRECONDITION_FAILED", "409,,CONFLICT,409,CONFLICT",
        "404,NoSuchUpload,UPLOAD_NOT_FOUND,404,NOT_FOUND", "400,fictional-private-provider-code,INVALID_REQUEST,400,"
            + "INVALID_REQUEST",
        "401,,AUTHENTICATION,401,AUTHENTICATION", "403,,ACCESS_DENIED,403,ACCESS_DENIED",
        "404,,NOT_FOUND,404,NOT_FOUND", "429,,RATE_LIMITED,429,RATE_LIMITED",
        "500,,PROVIDER_INTERNAL_ERROR,500,PROVIDER_INTERNAL_ERROR", "502,,BAD_GATEWAY,502,BAD_GATEWAY",
        "503,,SERVICE_UNAVAILABLE,503,SERVICE_UNAVAILABLE", "504,,GATEWAY_TIMEOUT,504,GATEWAY_TIMEOUT",
        "777,fictional-private-provider-code,SERVICE_ERROR,UNKNOWN,SERVICE_ERROR"
    })
    void completionRefusalRecordsOnlySafeReasonAndBoundedStatus(int status, String providerCode, String reason,
        String safeStatus, String category) throws Exception
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
            .thenReturn(CreateMultipartUploadResponse.builder().uploadId("fictional-private-handle").build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
            .thenReturn(UploadPartResponse.builder().eTag("fictional-etag").build());
        var refusal = S3Exception.builder().statusCode(status).message("fictional-private-message");
        if (providerCode != null)
        {
            refusal.awsErrorDetails(AwsErrorDetails.builder().errorCode(providerCode)
                .errorMessage("fictional-private-service-message").build());
        }
        // Opaque IDs may contain characters also found in paths, keys or credentials. Never log them verbatim.
        refusal.requestId("0123abcdef").extendedRequestId("opaque/fictional+provider=id");
        when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).thenThrow(refusal.build());
        String code = providerCode == null || "fictional-private-provider-code".equals(providerCode)
            ? "UNKNOWN" : providerCode;
        assertSafeFailure(storage, candidate, "COMPLETE", reason + " serviceStatus=" + safeStatus
            + " serviceCategory=" + category + " providerCode=" + code
            + " providerRequestIdHash=f4d2fa8f1907ba3ce0195c1fe2da3d05 extendedRequestIdHash="
            + "49495e762713b979dc930ae314069b1e");
        org.mockito.Mockito.verify(client).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
    }

    @ParameterizedTest
    @CsvSource({"TIMEOUT,TIMEOUT", "DNS,DNS", "CONNECT,CONNECT", "TLS,TLS", "IO,IO"})
    void sdkClientFailureClassifiesNestedCauseWithoutLoggingMessages(String input, String expected) throws Exception
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var cause = switch (input)
        {
            case "TIMEOUT" -> new java.net.SocketTimeoutException("fictional-private-token");
            case "DNS" -> new java.net.UnknownHostException("private-host.invalid");
            case "CONNECT" -> new java.net.ConnectException("fictional-private-host");
            case "TLS" -> new javax.net.ssl.SSLException("fictional-private-cert");
            default -> new java.io.IOException("fictional-private-path");
        };
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class))).thenThrow(
            software.amazon.awssdk.core.exception.SdkClientException.create("fictional-private-sdk-message",
                new java.io.IOException("fictional-wrapper", cause)));
        assertSafeFailure(storage, storage.prepare(UUID.randomUUID(), UUID.randomUUID()), "CREATE",
            "CLIENT_FAILURE exceptionClass=SdkClientException causeCategory=" + expected);
    }

    private static void assertSafeFailure(S3OriginalDocumentStorage storage,
        OriginalDocumentStorage.Candidate candidate, String phase, String code) throws Exception
    {
        var logger = (Logger) LoggerFactory.getLogger(S3OriginalDocumentStorage.class);
        var appender = new ListAppender<ILoggingEvent>();
        var previousLevel = logger.getLevel();
        var previousAdditive = logger.isAdditive();
        var previousMdc = MDC.getCopyOfContextMap();
        try
        {
            appender.setContext(logger.getLoggerContext());
            appender.start();
            logger.setAdditive(false);
            logger.addAppender(appender);
            logger.setLevel(Level.WARN);
            String requestId = UUID.randomUUID().toString();
            MDC.put("requestId", requestId);
            var expectedMdc = MDC.getCopyOfContextMap();
            var input = new ByteArrayInputStream(DocumentTestFiles.png());
            var failure = assertThrows(DocumentStorageException.class, () ->
            {
                try (var staged = storage.stage(input, candidate, null))
                {
                    storage.publish(candidate, staged);
                }
            });
            assertEquals(DocumentStorageException.Code.UNAVAILABLE, failure.code());
            assertNull(failure.getCause());
            assertEquals(1, appender.list.size());
            var event = appender.list.getFirst();
            assertEquals(Level.WARN, event.getLevel());
            assertEquals("event=DOCUMENT_UPLOAD_FAILED operation=UPLOAD phase=" + phase + " failureCode=" + code,
                event.getFormattedMessage());
            assertNull(event.getThrowableProxy());
            assertEquals(requestId, event.getMDCPropertyMap().get("requestId"));
            assertEquals(expectedMdc, MDC.getCopyOfContextMap());
        } finally
        {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            logger.setAdditive(previousAdditive);
            appender.stop();
            if (previousMdc == null)
            {
                MDC.clear();
            } else
            {
                MDC.setContextMap(previousMdc);
            }
        }
    }
}

package com.docukore.cabinet.patient.document;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercises private diagnostics at the real adapter boundary with a fake provider and no network. */
@org.junit.jupiter.api.extension.ExtendWith(com.docukore.support.ApplicationLoggingExtension.class)
class S3UploadDiagnosticsTest
{
    /** Excluded even if supplied as an exception message, suppressed failure, or synthetic stack frame. */
    private static final String EXCLUDED = "fictional-filename.pdf https://fictional.invalid/path?sig=fake"
        + " fictional-document-bytes fictional-opaque-handle fictional-token";
    /** The real private logger hierarchy, not a nonadditive logger configured by the test. */
    private final Logger diagnostic = (Logger) LoggerFactory.getLogger("com.docukore.diagnostics.internal.document");
    /** Includes events propagated by ordinary application or framework loggers. */
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** Only the private logger's threshold is overridden; routing is left intact. */
    private Level previousLevel;
    /** Preserve the request context of the calling test thread. */
    private String previousRequestId;
    /** Synthetic correlation shared by the control and real adapter call. */
    private final String requestId = UUID.randomUUID().toString();
    /** Captures the producer before any sink formatting or redaction. */
    private final ListAppender<ILoggingEvent> internal = new ListAppender<>();
    /** Proves the document diagnostic and its arguments do not reach other appenders. */
    private final ListAppender<ILoggingEvent> ordinary = new ListAppender<>();
    /** Synthetic private spool; never uses the installation. */
    @TempDir
    Path temporary;

    @BeforeEach
    void captureBothDestinations()
    {
        previousRequestId = MDC.get("requestId");
        MDC.put("requestId", requestId);
        previousLevel = diagnostic.getLevel();
        diagnostic.setLevel(Level.WARN);
        internal.setContext(diagnostic.getLoggerContext());
        ordinary.setContext(root.getLoggerContext());
        internal.start();
        ordinary.start();
        diagnostic.addAppender(internal);
        root.addAppender(ordinary);
        root.warn("event=DOCUMENT_TEST_CONTROL");
    }

    @AfterEach
    void releaseCaptures()
    {
        diagnostic.detachAppender(internal);
        diagnostic.setLevel(previousLevel);
        root.detachAppender(ordinary);
        internal.stop();
        ordinary.stop();
        if (previousRequestId == null)
        {
            MDC.remove("requestId");
        } else
        {
            MDC.put("requestId", previousRequestId);
        }
    }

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

    private void assertSafeFailure(S3OriginalDocumentStorage storage, OriginalDocumentStorage.Candidate candidate,
        String phase, String code) throws Exception
    {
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
        assertEquals(0, failure.getSuppressed().length);
        assertEvent("UPLOAD", phase, code);
        assertEquals(expectedMdc, MDC.getCopyOfContextMap());
    }

    @ParameterizedTest
    @CsvSource({"404,NOT_FOUND,NOT_FOUND", "416,INVALID_RANGE,SERVICE_ERROR", "503,UNAVAILABLE,SERVICE_UNAVAILABLE"})
    void openKeepsItsPublicMappingAndRetainsTheFailureOutsideTheThrowableChain(int status,
        DocumentStorageException.Code publicCode, String category)
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var original = S3Exception.builder().statusCode(status).message(EXCLUDED).requestId(EXCLUDED)
            .extendedRequestId(EXCLUDED).awsErrorDetails(AwsErrorDetails.builder().errorCode(EXCLUDED)
                .errorMessage(EXCLUDED).build()).build();
        original.addSuppressed(new IOException(EXCLUDED));
        original.setStackTrace(new StackTraceElement[] {
            new StackTraceElement("software.amazon.awssdk." + EXCLUDED, EXCLUDED, EXCLUDED, 21)
        });
        when(client.getObject(any(GetObjectRequest.class))).thenAnswer(invocation ->
        {
            throw original;
        });
        var receipt = new OriginalDocumentStorage.Receipt(candidate.provider(), candidate.key(), EXCLUDED);
        var failure = assertThrows(DocumentStorageException.class, () -> storage.open(receipt, 0, 1));
        assertPrivateOriginal(failure, publicCode, original);
        var event = assertEvent("OPEN", "GET_OBJECT", category + " serviceStatus=" + status + " serviceCategory="
            + category + " providerCode=UNKNOWN providerRequestIdHash=");
        assertTrue(event.getFormattedMessage().contains("S3OriginalDocumentStorage.open:"));
        assertTrue(event.getFormattedMessage().contains("[unverified frame]"));
    }

    @Test
    void nestedServiceRefusalPreservesTheActualClientWrapperAndItsBoundedProviderEvidence()
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var refusal = S3Exception.builder().statusCode(503).message(EXCLUDED).requestId("0123abcdef")
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("SlowDown").errorMessage(EXCLUDED).build()).build();
        var wrapper = new IllegalStateException(EXCLUDED, refusal);
        when(client.getObject(any(GetObjectRequest.class))).thenAnswer(invocation ->
        {
            throw wrapper;
        });
        var receipt = storage.prepare(UUID.randomUUID(), UUID.randomUUID()).receipt();
        var failure = assertThrows(DocumentStorageException.class, () -> storage.open(receipt, 0, 1));
        assertPrivateOriginal(failure, DocumentStorageException.Code.UNAVAILABLE, wrapper);
        var message = assertEvent("OPEN", "GET_OBJECT", "CLIENT_FAILURE").getFormattedMessage();
        assertTrue(message.contains("Caused by: software.amazon.awssdk.services.s3.model.S3Exception"));
        assertTrue(message.contains("serviceStatus=503 serviceCategory=SERVICE_UNAVAILABLE providerCode=SlowDown"));
        assertTrue(message.contains("providerRequestIdHash=f4d2fa8f1907ba3ce0195c1fe2da3d05"));
        assertTrue(message.contains(wrapper.getStackTrace()[0].getMethodName() + ":"));
    }

    @Test
    void invalidOpenResponseAbortsWithoutRenderingTheReturnedHeaders()
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var response = GetObjectResponse.builder().contentLength(1L).contentRange(EXCLUDED).build();
        var stream = org.mockito.Mockito.spy(new ResponseInputStream<>(response,
            new ByteArrayInputStream(new byte[1])));
        when(client.getObject(any(GetObjectRequest.class))).thenReturn(stream);
        var failure = assertThrows(DocumentStorageException.class, () -> storage.open(candidate.receipt(), 0, 1));
        assertEquals(DocumentStorageException.Code.UNAVAILABLE, failure.code());
        assertEvent("OPEN", "GET_OBJECT", "INVALID_RESPONSE");
        org.mockito.Mockito.verify(stream).abort();
    }

    @ParameterizedTest
    @CsvSource({"READ_BODY", "AVAILABLE_BODY", "CLOSE_BODY"})
    void lateTransportFailureCannotEscapeThroughReadAvailableOrClose(String phase) throws Exception
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var original = new IllegalStateException(EXCLUDED, new IOException(EXCLUDED));
        original.addSuppressed(new IOException(EXCLUDED));
        var response = GetObjectResponse.builder().contentLength(1L).contentRange("bytes 0-0/1").build();
        var body = new ByteArrayInputStream(new byte[1])
        {
            @Override
            public int read(byte[] bytes, int offset, int length)
            {
                throw original;
            }

            @Override
            public int available()
            {
                throw original;
            }

            @Override
            public void close()
            {
                if ("CLOSE_BODY".equals(phase))
                {
                    throw original;
                }
            }
        };
        when(client.getObject(any(GetObjectRequest.class))).thenReturn(new ResponseInputStream<>(response, body));
        var opened = storage.open(candidate.receipt(), 0, 1);
        var failure = assertThrows(DocumentStorageException.class, () ->
        {
            try (opened)
            {
                if ("READ_BODY".equals(phase))
                {
                    opened.read();
                } else if ("AVAILABLE_BODY".equals(phase))
                {
                    opened.available();
                }
            }
        });
        assertPrivateOriginal(failure, DocumentStorageException.Code.UNAVAILABLE, original);
        assertEvent("OPEN", phase, "CLIENT_FAILURE exceptionClass=IllegalStateException causeCategory=IO");
    }

    @Test
    void lostMultipartReplayRetainsTheFileFailureWithoutDisclosingTheSpool() throws Exception
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
            .thenReturn(CreateMultipartUploadResponse.builder().uploadId(EXCLUDED).build());
        when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenAnswer(invocation ->
        {
            Files.delete(temporary.resolve(candidate.ownerId().toString()).resolve(candidate.instanceId().toString())
                .resolve(candidate.attemptId().toString()).resolve("payload.stage"));
            RequestBody body = invocation.getArgument(1);
            try (var replay = body.contentStreamProvider().newStream())
            {
                return fail("A missing replay spool must not be dispatched");
            }
        });
        var failure = assertThrows(DocumentStorageException.class, () -> storage.stage(
            new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null));
        var origin = org.junit.jupiter.api.Assertions.assertInstanceOf(NoSuchFileException.class,
            failure.originalFailure());
        assertTrue(origin.getFile().contains(candidate.attemptId().toString()));
        assertNull(failure.getCause());
        var event = assertEvent("UPLOAD", "UPLOAD_PART", "UNAVAILABLE");
        assertTrue(event.getFormattedMessage().contains("S3OriginalDocumentStorage.part:"));
        assertFalse(event.getFormattedMessage().contains("payload.stage"));
        assertFalse(event.getFormattedMessage().contains(candidate.attemptId().toString()));
    }

    @Test
    void stagedSourceFailureRecordsItsOriginRatherThanOnlyTheSanitizingBoundary()
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var original = new IOException(EXCLUDED);
        var input = new java.io.InputStream()
        {
            @Override
            public int read() throws IOException
            {
                throw original;
            }
        };
        var failure = assertThrows(DocumentStorageException.class, () -> storage.stage(input, candidate, null));
        assertPrivateOriginal(failure, DocumentStorageException.Code.UNAVAILABLE, original);
        var event = assertEvent("UPLOAD", "STAGE", "STAGING_UNAVAILABLE");
        assertTrue(event.getFormattedMessage().contains("java.io.IOException"));
        assertTrue(event.getFormattedMessage().contains(original.getStackTrace()[0].getMethodName() + ":"));
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void eraseFailureAfterSettlementIsNotAnUploadOrAnErasureReceipt()
    {
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var original = new IllegalStateException(EXCLUDED, new SocketTimeoutException(EXCLUDED));
        when(client.listMultipartUploads(any(ListMultipartUploadsRequest.class))).thenThrow(original);
        var settled = new AtomicBoolean();
        var failure = assertThrows(DocumentStorageException.class, () -> storage.eraseAfterSettlement(candidate,
            () -> null, call -> settled.set(true)));
        assertTrue(settled.get());
        assertPrivateOriginal(failure, DocumentStorageException.Code.UNAVAILABLE, original);
        var event = assertEvent("ERASE", "ARTIFACTS", "CLIENT_FAILURE exceptionClass=IllegalStateException"
            + " causeCategory=TIMEOUT");
        assertTrue(event.getFormattedMessage().contains("Caused by: java.net.SocketTimeoutException"));
    }

    @Test
    void failedProbeDoesNotAcknowledgeEraseOrReportAnUploadFailure()
    {
        diagnostic.setLevel(Level.DEBUG);
        var client = mock(S3Client.class);
        var storage = new S3OriginalDocumentStorage(client, "fictional-private", "originals", temporary,
            new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var original = S3Exception.builder().statusCode(403).message(EXCLUDED).build();
        when(client.listParts(any(ListPartsRequest.class))).thenThrow(original);
        var pending = new OriginalDocumentStorage.ProviderCall("UPLOAD_PART", EXCLUDED, 1);
        var failure = assertThrows(DocumentStorageException.class, () -> storage.eraseAfterSettlement(candidate,
            () -> pending, call -> fail("Acknowledged an unreadable probe")));
        assertPrivateOriginal(failure, DocumentStorageException.Code.SETTLEMENT_UNKNOWN, original);
        var event = assertEvent("SETTLEMENT_PROBE", "UPLOAD_PART", "ACCESS_DENIED serviceStatus=403"
            + " serviceCategory=ACCESS_DENIED providerCode=UNKNOWN providerRequestIdHash=ABSENT"
            + " extendedRequestIdHash=ABSENT");
        assertTrue(event.getFormattedMessage().contains("software.amazon.awssdk.services.s3.model.S3Exception"));
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never())
            .listMultipartUploads(any(ListMultipartUploadsRequest.class));
    }

    private static void assertPrivateOriginal(DocumentStorageException failure, DocumentStorageException.Code code,
        Throwable original)
    {
        assertEquals(code, failure.code());
        assertSame(original, failure.originalFailure());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.getMessage().contains("fictional"));
    }

    private ILoggingEvent assertEvent(String operation, String phase, String code)
    {
        assertEquals(1, internal.list.size(), "Expected one stage event, not a terminal failure and a stage");
        var event = internal.list.getFirst();
        assertEquals(diagnostic.getName(), event.getLoggerName());
        assertEquals("SETTLEMENT_PROBE".equals(operation) ? Level.DEBUG : Level.WARN, event.getLevel());
        assertEquals(requestId, event.getMDCPropertyMap().get("requestId"));
        assertTrue(event.getFormattedMessage().startsWith("event=DOCUMENT_" + operation + "_FAILED operation="
            + operation + " scope=STAGE phase=" + phase + " failureCode=" + code));
        assertNull(event.getThrowableProxy());
        for (Object argument : event.getArgumentArray())
        {
            assertTrue(argument instanceof String, "Emit only bounded fields, not objects for a sink to redact");
            assertNoPrivateText((String) argument);
        }
        assertNoPrivateText(event.getFormattedMessage());
        assertTrue(ordinary.list.stream().anyMatch(e -> "event=DOCUMENT_TEST_CONTROL".equals(e.getFormattedMessage())));
        for (var seen : ordinary.list)
        {
            assertFalse(seen.getLoggerName().startsWith("com.docukore.diagnostics.internal"));
            assertFalse(seen.getFormattedMessage().contains("failureCode="));
            assertNoPrivateText(seen.getFormattedMessage());
            assertNull(seen.getThrowableProxy());
        }
        return event;
    }

    private static void assertNoPrivateText(String text)
    {
        for (String marker : EXCLUDED.split(" "))
        {
            assertFalse(text.contains(marker), "An excluded document marker reached a log event");
        }
        assertFalse(text.contains("fictional-private"));
        assertFalse(text.contains("opaque/fictional"));
        assertFalse(text.contains("0123abcdef"));
    }
}

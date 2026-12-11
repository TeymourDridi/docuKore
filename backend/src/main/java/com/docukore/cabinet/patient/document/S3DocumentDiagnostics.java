package com.docukore.cabinet.patient.document;

import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import org.slf4j.Logger;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/** S3 stage evidence, not the outcome of the enclosing upload or recovery attempt. */
final class S3DocumentDiagnostics
{
    /** Dedicated nonadditive destination. Never pass a throwable, request, receipt or response to it. */
    private static final Logger LOG = PrivateDiagnostics.logger("document");
    /** Real local frames, independent of provider-supplied exception stacks and filenames. */
    private static final StackWalker FRAMES = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private S3DocumentDiagnostics()
    {
    }

    /** Fixed operations; in particular a settlement observation is neither an upload nor an erasure. */
    enum Operation
    {
        /** Multipart staging and publication. */
        UPLOAD,
        /** Authorized range read. */
        OPEN,
        /** Removal of settled artifacts. */
        ERASE,
        /** Read-only proof of a previously dispatched mutation. */
        SETTLEMENT_PROBE
    }

    static DocumentStorageException failed(Operation operation, String phase, DocumentStorageException.Code publicCode,
        Exception failure)
    {
        String fields;
        if (failure instanceof S3Exception service)
        {
            fields = serviceFields(service);
        } else if (failure instanceof DocumentStorageException storage)
        {
            fields = "failureCode=" + storage.code().name();
        } else
        {
            fields = clientFields(failure);
        }
        report(operation, phase, fields, failure);
        if (failure instanceof DocumentStorageException storage && storage.code() == publicCode)
        {
            return storage; // Preserve any private source/replay evidence, not a second wrapper.
        }
        return new DocumentStorageException(publicCode, failure);
    }

    static void stage(Operation operation, String phase, String code)
    {
        stage(operation, phase, code, null);
    }

    static void stage(Operation operation, String phase, String code, DocumentStorageException original)
    {
        report(operation, phase, "failureCode=" + code, original);
    }

    private static void report(Operation operation, String phase, String fields, Exception failure)
    {
        // The recovery coordinator warns once after the durable transition to manual review.
        var event = operation == Operation.SETTLEMENT_PROBE ? LOG.atDebug() : LOG.atWarn();
        if (operation == Operation.SETTLEMENT_PROBE ? LOG.isDebugEnabled() : LOG.isWarnEnabled())
        {
            String frames = failure == null ? localFrames()
                : DocumentFailureProjection.render(failure) + "\nboundaryFrames=" + localFrames();
            event.log("event=DOCUMENT_{}_FAILED operation={} scope=STAGE phase={} {} stackFrames={}",
                operation.name(), operation.name(), phase, fields, frames);
        }
    }

    static String serviceFields(S3Exception failure)
    {
        int status = failure.statusCode();
        String category = switch (status)
        {
            case 400 -> "INVALID_REQUEST";
            case 401 -> "AUTHENTICATION";
            case 403 -> "ACCESS_DENIED";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            case 412 -> "PRECONDITION_FAILED";
            case 429 -> "RATE_LIMITED";
            case 500 -> "PROVIDER_INTERNAL_ERROR";
            case 501 -> "FEATURE_UNSUPPORTED";
            case 502 -> "BAD_GATEWAY";
            case 503 -> "SERVICE_UNAVAILABLE";
            case 504 -> "GATEWAY_TIMEOUT";
            default -> "SERVICE_ERROR";
        };
        var details = failure.awsErrorDetails();
        String code = details == null ? null : details.errorCode();
        // A provider can put arbitrary data even in its error code. Log only actual, recognized protocol codes.
        String reason = switch (code)
        {
            case "EntityTooSmall" -> "PART_TOO_SMALL";
            case "InvalidPart" -> "PART_REJECTED";
            case "InvalidPartOrder" -> "PART_ORDER_REJECTED";
            case "MalformedXML" -> "MANIFEST_REJECTED";
            case "BadDigest", "InvalidDigest" -> "CHECKSUM_REJECTED";
            case "NoSuchUpload" -> "UPLOAD_NOT_FOUND";
            case "NotImplemented", "UnsupportedHeader", "UnsupportedOperation", "UnsupportedArgument" ->
                "FEATURE_UNSUPPORTED";
            case "InvalidRequest", "InvalidArgument", "AccessDenied", "InvalidAccessKeyId", "SignatureDoesNotMatch",
                "NoSuchBucket", "NoSuchKey", "NoSuchVersion", "NotFound", "PreconditionFailed", "InternalError",
                "ServiceUnavailable", "SlowDown", "RequestTimeout" -> category;
            case null, default -> null;
        };
        String boundedStatus = status >= 100 && status <= 599 ? Integer.toString(status) : "UNKNOWN";
        return "failureCode=" + (reason == null ? category : reason) + " serviceStatus=" + boundedStatus
            + " serviceCategory=" + category + " providerCode=" + (reason == null ? "UNKNOWN" : code)
            + " providerRequestIdHash=" + fingerprint(failure.requestId())
            + " extendedRequestIdHash=" + fingerprint(failure.extendedRequestId());
    }

    private static String fingerprint(String id)
    {
        if (id == null || id.isBlank())
        {
            return "ABSENT";
        }
        // Comparable with provider-side evidence without printing even a credential-shaped ID or a signed path.
        byte[] hash = ProtectedDocumentFiles.sha256().digest(id.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hash, 0, 16);
    }

    private static String clientFields(Exception failure)
    {
        String type = switch (failure)
        {
            case ApiCallTimeoutException timeout -> "ApiCallTimeoutException";
            case ApiCallAttemptTimeoutException timeout -> "ApiCallAttemptTimeoutException";
            case SdkClientException sdk -> "SdkClientException";
            case java.io.UncheckedIOException io -> "UncheckedIOException";
            case IOException io -> "IOException";
            case IllegalStateException state -> "IllegalStateException";
            case IllegalArgumentException argument -> "IllegalArgumentException";
            default -> "RuntimeException";
        };
        return "failureCode=CLIENT_FAILURE exceptionClass=" + type + " causeCategory=" + causeCategory(failure);
    }

    private static String localFrames()
    {
        // A separately labelled catch site remains useful when a provider sent no verifiable original frame.
        return FRAMES.walk(frames -> frames.filter(frame -> frame.getDeclaringClass() == S3OriginalDocumentStorage.class
                || frame.getDeclaringClass() == DocumentRangeInputStream.class)
            .limit(4).map(frame -> frame.getDeclaringClass().getSimpleName() + "." + frame.getMethodName()
                + ":" + frame.getLineNumber()).collect(Collectors.joining(",")));
    }

    private static String causeCategory(Throwable cause)
    {
        String fallback = "OTHER";
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause())
        {
            if (cause instanceof SocketTimeoutException || cause instanceof TimeoutException
                || cause instanceof ApiCallTimeoutException || cause instanceof ApiCallAttemptTimeoutException)
            {
                return "TIMEOUT";
            }
            if (cause instanceof UnknownHostException)
            {
                return "DNS";
            }
            if (cause instanceof ConnectException)
            {
                return "CONNECT";
            }
            if (cause instanceof SSLException)
            {
                return "TLS";
            }
            if (cause instanceof IOException)
            {
                fallback = "IO";
            }
        }
        return fallback;
    }
}

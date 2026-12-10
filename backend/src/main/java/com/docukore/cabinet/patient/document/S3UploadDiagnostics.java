package com.docukore.cabinet.patient.document;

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

/** Private upload diagnostics. Provider text, paths and opaque identifiers never enter the application log. */
final class S3UploadDiagnostics
{
    private S3UploadDiagnostics()
    {
    }

    static void service(Logger log, String phase, S3Exception failure)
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
        log.warn("event=DOCUMENT_UPLOAD_FAILED operation=UPLOAD phase={} failureCode={} serviceStatus={}"
                + " serviceCategory={} providerCode={} providerRequestIdHash={} extendedRequestIdHash={}",
            phase, reason == null ? category : reason, boundedStatus, category, reason == null ? "UNKNOWN" : code,
            fingerprint(failure.requestId()), fingerprint(failure.extendedRequestId()));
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

    static void client(Logger log, String phase, RuntimeException failure)
    {
        String type = switch (failure)
        {
            case ApiCallTimeoutException timeout -> "ApiCallTimeoutException";
            case ApiCallAttemptTimeoutException timeout -> "ApiCallAttemptTimeoutException";
            case SdkClientException sdk -> "SdkClientException";
            case java.io.UncheckedIOException io -> "UncheckedIOException";
            case IllegalStateException state -> "IllegalStateException";
            case IllegalArgumentException argument -> "IllegalArgumentException";
            default -> "RuntimeException";
        };
        log.warn("event=DOCUMENT_UPLOAD_FAILED operation=UPLOAD phase={} failureCode=CLIENT_FAILURE"
            + " exceptionClass={} causeCategory={}", phase, type, causeCategory(failure));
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

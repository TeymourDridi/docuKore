package com.docukore.cabinet.patient.document;

import com.docukore.infrastructure.web.ApiError;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Patient document errors without storage paths, provider handles or persistence details. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PatientDocumentErrors
{
    /**
     * Convert document failures to the safe public error contract.
     *
     * @param failure document failure
     * @param transport response whose committed state prevents a safe body rewrite
     * @return fixed public error response
     */
    @ExceptionHandler(PatientDocumentFailure.class)
    public ResponseEntity<ApiError> documentFailure(PatientDocumentFailure failure,
        HttpServletResponse transport)
    {
        if (transport.isCommitted())
        {
            // Let the container abort the short fixed-length body instead of leaving a keep-alive client waiting.
            throw failure;
        }
        var response = ResponseEntity.status(failure.status()).cacheControl(ApiError.NO_STORE);
        if (failure.status() == 416 && failure.length() != null)
        {
            response.header("Content-Range", "bytes */" + failure.length());
        }
        return response.body(new ApiError(failure.code(), "Document operation could not be completed."));
    }

    /**
     * Convert bounded storage failures to fixed public error codes.
     *
     * @param failure storage failure with a bounded category
     * @return fixed public error response
     */
    @ExceptionHandler(DocumentStorageException.class)
    public ResponseEntity<ApiError> documentStorageFailure(DocumentStorageException failure)
    {
        return switch (failure.code())
        {
            case INVALID_DOCUMENT -> ApiError.response(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "DOCUMENT_TYPE_UNSUPPORTED", "Document content is invalid or unsupported.");
            case LENGTH_MISMATCH -> ApiError.response(HttpStatus.BAD_REQUEST,
                "DOCUMENT_LENGTH_MISMATCH", "Document transfer is incomplete.");
            case NOT_FOUND -> ApiError.response(HttpStatus.NOT_FOUND,
                "DOCUMENT_CONTENT_UNAVAILABLE", "Document content is unavailable.");
            case INVALID_RANGE -> ApiError.response(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                "DOCUMENT_RANGE_INVALID", "Document range is invalid.");
            case WRITER_BUSY, SETTLEMENT_UNKNOWN -> ApiError.response(HttpStatus.CONFLICT,
                "DOCUMENT_UPLOAD_PENDING", "Document transfer has not settled.");
            case UNAVAILABLE -> ApiError.response(HttpStatus.SERVICE_UNAVAILABLE,
                "DOCUMENT_STORAGE_UNAVAILABLE", "Document storage is unavailable.");
        };
    }
}

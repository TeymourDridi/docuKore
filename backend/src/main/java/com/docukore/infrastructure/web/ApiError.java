package com.docukore.infrastructure.web;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Safe public API error body returned for every failed request.
 *
 * @param code stable failure code
 * @param message fixed public explanation
 */
public record ApiError(String code, String message)
{
    /** Business timestamps, patient data and credentials must never be cached by intermediaries. */
    public static final CacheControl NO_STORE = CacheControl.noStore();

    /** Build a no-store error response with the shared representation. */
    public static ResponseEntity<ApiError> response(HttpStatus status, String code, String message)
    {
        return ResponseEntity.status(status).cacheControl(NO_STORE).body(new ApiError(code, message));
    }
}

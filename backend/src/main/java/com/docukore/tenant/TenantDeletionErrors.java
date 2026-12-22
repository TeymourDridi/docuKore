package com.docukore.tenant;

import com.docukore.infrastructure.web.ApiError;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Fallback public response when tenant deletion readiness fails outside permission-management routes.
 *
 * <p>Feature-specific advice classes ordered at {@link Ordered#HIGHEST_PRECEDENCE} remain ahead of
 * this fallback when a route defines a narrower message.</p>
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class TenantDeletionErrors
{
    @ExceptionHandler(TenantDeletionReadiness.Unavailable.class)
    ResponseEntity<ApiError> deletionUnavailable()
    {
        return ApiError.response(HttpStatus.SERVICE_UNAVAILABLE, "DELETION_UNAVAILABLE",
            "Record deletion is unavailable.");
    }
}

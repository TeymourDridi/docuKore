package com.docukore.infrastructure.web;

import jakarta.persistence.PersistenceException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Consistent public responses for cross-cutting failures.
 *
 * <p>Feature advice classes are ordered ahead of this advice so they can keep feature-specific
 * messages, extra fields or status codes where the contract differs.</p>
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class SharedApiErrors
{
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ApiError> accessDenied()
    {
        return ApiError.response(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Request denied.");
    }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ApiError> authenticationFailed()
    {
        return ApiError.response(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED", "Authentication failed.");
    }

    @ExceptionHandler({InvalidQuery.class, HttpMessageNotReadableException.class,
                       MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> invalidInput()
    {
        return ApiError.response(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ValidationError> validationFailure(MethodArgumentNotValidException exception)
    {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (var error : exception.getBindingResult().getFieldErrors())
        {
            String message = ValidationError.fieldMessage(error.getField());
            if (message != null)
            {
                fieldErrors.put(error.getField(), message);
            }
        }
        return ValidationError.response(fieldErrors);
    }

    @ExceptionHandler({DataAccessException.class, PersistenceException.class, TransactionException.class})
    ResponseEntity<ApiError> persistenceFailure()
    {
        return ApiError.response(HttpStatus.INTERNAL_SERVER_ERROR, "UNAVAILABLE", "Please try again later.");
    }
}

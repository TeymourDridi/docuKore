package com.docukore.identity.registration;

import com.docukore.infrastructure.web.ApiError;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Signup errors with fixed public messages and no registration or persistence details. */
@RestControllerAdvice(assignableTypes = SignupController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SignupErrors
{
    @ExceptionHandler(SignupService.Conflict.class)
    ResponseEntity<ApiError> conflict()
    {
        return ApiError.response(HttpStatus.CONFLICT, "REGISTRATION_CONFLICT",
            "Registration could not be accepted.");
    }

    @ExceptionHandler(SignupService.InvalidProof.class)
    ResponseEntity<ApiError> invalidProof()
    {
        return ApiError.response(HttpStatus.BAD_REQUEST, "INVALID_VERIFICATION",
            "Verification is invalid or expired.");
    }

    @ExceptionHandler(SignupService.RetryDenied.class)
    ResponseEntity<ApiError> retryDenied()
    {
        return ApiError.response(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Request denied.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiError> invalidInput()
    {
        return ApiError.response(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiError> persistenceFailure()
    {
        return ApiError.response(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE", "Please try again later.");
    }
}

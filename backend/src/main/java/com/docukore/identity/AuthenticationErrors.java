package com.docukore.identity;

import com.docukore.infrastructure.web.ApiError;
import com.docukore.infrastructure.web.ApiErrorResponses;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;

/** Authentication MVC errors and shared security-filter error responses. */
@RestControllerAdvice(assignableTypes = AuthenticationController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AuthenticationErrors
{
    /** Writes the same public JSON contract for security failures outside MVC. */
    private final ApiErrorResponses responses;

    public AuthenticationErrors(ApiErrorResponses responses)
    {
        this.responses = responses;
    }

    @ExceptionHandler(LocalSetupService.SetupUnavailable.class)
    ResponseEntity<ApiError> unavailable(LocalSetupService.SetupUnavailable error)
    {
        return ApiError.response(error.initialized() ? HttpStatus.CONFLICT : HttpStatus.NOT_FOUND,
            "SETUP_UNAVAILABLE", "Setup is unavailable.");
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

    void unauthenticated(HttpServletRequest request, HttpServletResponse response, Throwable failure) throws IOException
    {
        responses.writeSecurityError(request, response, 401, "AUTHENTICATION_FAILED", "Authentication failed.",
            failure);
    }

    void emailNotVerified(HttpServletRequest request, HttpServletResponse response, Throwable failure)
        throws IOException
    {
        responses.writeSecurityError(request, response, 401, "EMAIL_NOT_VERIFIED",
            "Verify your email before signing in.", failure);
    }

    void forbidden(HttpServletRequest request, HttpServletResponse response, Throwable failure) throws IOException
    {
        responses.writeSecurityError(request, response, 403, "ACCESS_DENIED", "Request denied.", failure);
    }
}

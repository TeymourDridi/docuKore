package com.docukore.cabinet.prescription;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import jakarta.persistence.PersistenceException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Safe design API errors without layout text or persistence details. */
@RestControllerAdvice(assignableTypes = {PrescriptionDesignController.class, PrescriptionSerialController.class})
public class PrescriptionDesignErrors
{
    @ExceptionHandler(PrescriptionLayout.InvalidInput.class)
    ResponseEntity<ApiError> invalidInput()
    {
        return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    @ExceptionHandler(AuthenticationCredentialsNotFoundException.class)
    ResponseEntity<ApiError> unauthenticated()
    {
        return error(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED", "Authentication failed.");
    }

    @ExceptionHandler({AccessDeniedException.class, com.docukore.cabinet.access.AccessDeniedException.class})
    ResponseEntity<ApiError> accessDenied()
    {
        return error(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Request denied.");
    }

    @ExceptionHandler(CabinetAuthorizationService.CabinetSelectionRequired.class)
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return error(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED",
            "Select a cabinet before accessing prescriptions.");
    }

    @ExceptionHandler(PrescriptionDesignService.ContextChanged.class)
    ResponseEntity<ApiError> contextChanged()
    {
        return error(HttpStatus.CONFLICT, "PRESCRIPTION_CONTEXT_CHANGED", "Reopen the prescription designer.");
    }

    @ExceptionHandler(PrescriptionSerialService.SerialMissing.class)
    ResponseEntity<ApiError> serialMissing()
    {
        return error(HttpStatus.CONFLICT, "PRESCRIPTION_SERIAL_MISSING", "The saved design has no serial element.");
    }

    @ExceptionHandler(PrescriptionSerialService.CountChanged.class)
    ResponseEntity<ApiError> countChanged()
    {
        return error(HttpStatus.CONFLICT, "PRESCRIPTION_JOB_COUNT_CHANGED",
            "Create a new print job to change quantity.");
    }

    @ExceptionHandler(PrescriptionSerialService.JobExpired.class)
    ResponseEntity<ApiError> jobExpired()
    {
        return error(HttpStatus.GONE, "PRESCRIPTION_JOB_EXPIRED", "Create a new print job.");
    }

    @ExceptionHandler({DataAccessException.class, PersistenceException.class})
    ResponseEntity<ApiError> persistenceFailure()
    {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "UNAVAILABLE", "Please try again later.");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message)
    {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }

    /**
     * Safe stable error information.
     *
     * @param code error identifier
     * @param message fixed public explanation
     */
    record ApiError(String code, String message)
    {
    }
}

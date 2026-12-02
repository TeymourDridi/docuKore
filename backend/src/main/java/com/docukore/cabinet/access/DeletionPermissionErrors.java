package com.docukore.cabinet.access;

import com.docukore.tenant.TenantDeletionReadiness;
import jakarta.persistence.PersistenceException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Stable public permission-management errors with no membership or persistence details. */
@RestControllerAdvice(assignableTypes = {DeletionPermissionController.class, TeamAccessController.class})
public class DeletionPermissionErrors
{
    @ExceptionHandler({AccessDeniedException.class, org.springframework.security.access.AccessDeniedException.class})
    ResponseEntity<ApiError> accessDenied()
    {
        return error(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Request denied.");
    }

    @ExceptionHandler(CabinetAuthorizationService.CabinetSelectionRequired.class)
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return error(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED", "Select a cabinet before managing deletion.");
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> invalidInput()
    {
        return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    @ExceptionHandler(DeletionPermissionService.MembershipNotFound.class)
    ResponseEntity<ApiError> membershipNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "MEMBERSHIP_NOT_FOUND", "Membership not found.");
    }

    @ExceptionHandler(DeletionPermissionService.NotGrantable.class)
    ResponseEntity<ApiError> notGrantable()
    {
        return error(HttpStatus.CONFLICT, "DELETION_PERMISSION_NOT_GRANTABLE", "The member needs write permission.");
    }

    @ExceptionHandler(TenantDeletionReadiness.Unavailable.class)
    ResponseEntity<ApiError> deletionUnavailable()
    {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "DELETION_UNAVAILABLE", "Deletion is not available.");
    }

    @ExceptionHandler(DeletionPermissionService.ReadWriteManagementUnavailable.class)
    ResponseEntity<ApiError> readWriteUnavailable()
    {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "READ_WRITE_MANAGEMENT_UNAVAILABLE",
            "Read/Write permission management is not available.");
    }

    @ExceptionHandler({DataAccessException.class, PersistenceException.class, TransactionException.class})
    ResponseEntity<ApiError> persistenceFailure()
    {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "UNAVAILABLE", "Please try again later.");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message)
    {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }

    /**
     * Fixed, value-free error response.
     *
     * @param code the client-facing error code
     * @param message the safe fallback message
     */
    record ApiError(String code, String message)
    {
    }
}

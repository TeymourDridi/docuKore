package com.docukore.cabinet.access;

import com.docukore.infrastructure.web.ApiError;
import com.docukore.tenant.TenantDeletionReadiness;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Stable public permission-management errors with no membership or persistence details. */
@RestControllerAdvice(assignableTypes = {DeletionPermissionController.class, TeamAccessController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DeletionPermissionErrors
{
    @ExceptionHandler(CabinetSelectionRequired.class)
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return ApiError.response(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED",
            "Select a cabinet before managing deletion.");
    }

    @ExceptionHandler(DeletionPermissionService.MembershipNotFound.class)
    ResponseEntity<ApiError> membershipNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "MEMBERSHIP_NOT_FOUND", "Membership not found.");
    }

    @ExceptionHandler(DeletionPermissionService.NotGrantable.class)
    ResponseEntity<ApiError> notGrantable()
    {
        return ApiError.response(HttpStatus.CONFLICT, "DELETION_PERMISSION_NOT_GRANTABLE",
            "The member needs write permission.");
    }

    @ExceptionHandler(TenantDeletionReadiness.Unavailable.class)
    ResponseEntity<ApiError> deletionUnavailable()
    {
        return ApiError.response(HttpStatus.SERVICE_UNAVAILABLE, "DELETION_UNAVAILABLE",
            "Deletion is not available.");
    }

    @ExceptionHandler(DeletionPermissionService.ReadWriteManagementUnavailable.class)
    ResponseEntity<ApiError> readWriteUnavailable()
    {
        return ApiError.response(HttpStatus.SERVICE_UNAVAILABLE, "READ_WRITE_MANAGEMENT_UNAVAILABLE",
            "Read/Write permission management is not available.");
    }
}

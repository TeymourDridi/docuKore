package com.docukore.cabinet.prescription;

import com.docukore.cabinet.access.CabinetSelectionRequired;
import com.docukore.infrastructure.web.ApiError;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Prescription designer and serial errors without exposing layout or persistence details. */
@RestControllerAdvice(assignableTypes = {PrescriptionDesignController.class, PrescriptionSerialController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PrescriptionDesignErrors
{
    @ExceptionHandler(PrescriptionLayout.InvalidInput.class)
    ResponseEntity<ApiError> invalidInput()
    {
        return ApiError.response(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    @ExceptionHandler(CabinetSelectionRequired.class)
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return ApiError.response(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED",
            "Select a cabinet before accessing prescriptions.");
    }

    @ExceptionHandler(PrescriptionDesignService.ContextChanged.class)
    ResponseEntity<ApiError> contextChanged()
    {
        return ApiError.response(HttpStatus.CONFLICT, "PRESCRIPTION_CONTEXT_CHANGED",
            "Reopen the prescription designer.");
    }

    @ExceptionHandler(PrescriptionSerialService.SerialMissing.class)
    ResponseEntity<ApiError> serialMissing()
    {
        return ApiError.response(HttpStatus.CONFLICT, "PRESCRIPTION_SERIAL_MISSING",
            "The saved design has no serial element.");
    }

    @ExceptionHandler(PrescriptionSerialService.CountChanged.class)
    ResponseEntity<ApiError> countChanged()
    {
        return ApiError.response(HttpStatus.CONFLICT, "PRESCRIPTION_JOB_COUNT_CHANGED",
            "Create a new print job to change quantity.");
    }

    @ExceptionHandler(PrescriptionSerialService.JobExpired.class)
    ResponseEntity<ApiError> jobExpired()
    {
        return ApiError.response(HttpStatus.GONE, "PRESCRIPTION_JOB_EXPIRED", "Create a new print job.");
    }
}

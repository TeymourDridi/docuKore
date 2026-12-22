package com.docukore.cabinet.consultation;

import com.docukore.cabinet.access.CabinetSelectionRequired;
import com.docukore.cabinet.patient.PatientNotFound;
import com.docukore.infrastructure.web.ApiError;
import com.docukore.infrastructure.web.ValidationError;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** Consultation-specific errors without exposing rejected values or persistence details. */
@RestControllerAdvice(assignableTypes = ConsultationController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ConsultationErrors
{
    @ExceptionHandler(InvalidConsultationInput.class)
    ResponseEntity<ValidationError> invalidInput(InvalidConsultationInput exception)
    {
        String field = exception.field();
        String message = ValidationError.fieldMessage(field);
        return ValidationError.response(message == null ? Map.of() : Map.of(field, message));
    }

    @ExceptionHandler(CabinetSelectionRequired.class)
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return ApiError.response(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED",
            "Select a cabinet before accessing patients.");
    }

    @ExceptionHandler(PatientNotFound.class)
    ResponseEntity<ApiError> patientNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "PATIENT_NOT_FOUND", "Patient not found.");
    }

    @ExceptionHandler(ConsultationNotFound.class)
    ResponseEntity<ApiError> consultationNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "CONSULTATION_NOT_FOUND", "Consultation not found.");
    }
}

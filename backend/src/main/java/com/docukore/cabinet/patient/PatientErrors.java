package com.docukore.cabinet.patient;

import com.docukore.cabinet.access.CabinetSelectionRequired;
import com.docukore.cabinet.patient.document.PatientDocumentController;
import com.docukore.cabinet.patient.medical.PatientMedicalInformationController;
import com.docukore.infrastructure.web.ApiError;
import com.docukore.infrastructure.web.ValidationError;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** Patient and patient-chart errors without exposing rejected values or persistence details. */
@RestControllerAdvice(assignableTypes = {
    PatientController.class, PatientMedicalInformationController.class, PatientDocumentController.class
})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PatientErrors
{
    @ExceptionHandler(InvalidPatientInput.class)
    ResponseEntity<ValidationError> invalidPatientInput(InvalidPatientInput exception)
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

    @ExceptionHandler(MedicalAlertNotFound.class)
    ResponseEntity<ApiError> medicalAlertNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "PATIENT_MEDICAL_ALERT_NOT_FOUND", "Medical alert not found.");
    }

    @ExceptionHandler(DeletionConfirmationRequired.class)
    ResponseEntity<ApiError> deletionConfirmationRequired()
    {
        return ApiError.response(HttpStatus.PRECONDITION_REQUIRED, "DELETION_CONFIRMATION_REQUIRED",
            "Confirm chart deletion.");
    }

    @ExceptionHandler(DeletionConfirmationStale.class)
    ResponseEntity<ApiError> deletionConfirmationStale()
    {
        return ApiError.response(HttpStatus.CONFLICT, "DELETION_CONFIRMATION_STALE",
            "Review and confirm chart deletion again.");
    }

    @ExceptionHandler(PatientHasAppointments.class)
    ResponseEntity<ApiError> patientHasAppointments()
    {
        return ApiError.response(HttpStatus.CONFLICT, "PATIENT_HAS_APPOINTMENTS",
            "This patient cannot be deleted because appointment history exists.");
    }

    @ExceptionHandler(PhoneConflict.class)
    ResponseEntity<ApiError> phoneConflict()
    {
        return ApiError.response(HttpStatus.CONFLICT, "PHONE_CONFLICT", "This phone number is already in use.");
    }

    @ExceptionHandler(NumberConflict.class)
    ResponseEntity<ApiError> numberConflict()
    {
        return ApiError.response(HttpStatus.CONFLICT, "PATIENT_NUMBER_CONFLICT",
            "A patient number could not be allocated.");
    }
}

package com.docukore.cabinet.patient;

import com.docukore.cabinet.access.AccessDeniedException;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.tenant.TenantDeletionReadiness;
import jakarta.persistence.PersistenceException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.LinkedHashMap;
import java.util.Map;

/** Patient error mapping without exposing rejected values or persistence details. */
@RestControllerAdvice(assignableTypes = {
    PatientController.class, ConsultationController.class, PatientMedicalInformationController.class,
    PatientDocumentController.class
})
public class PatientErrors
{
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ValidationError> validationFailure(MethodArgumentNotValidException exception)
    {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (var error : exception.getBindingResult().getFieldErrors())
        {
            addFieldError(fieldErrors, error.getField());
        }
        return invalidInput(fieldErrors);
    }

    @ExceptionHandler(PatientCreationService.InvalidInput.class)
    ResponseEntity<ValidationError> invalidInput(PatientCreationService.InvalidInput exception)
    {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        addFieldError(fieldErrors, exception.field());
        return invalidInput(fieldErrors);
    }

    @ExceptionHandler(PatientMedicalInformationRequest.InvalidInput.class)
    ResponseEntity<ValidationError> invalidMedicalInformation(PatientMedicalInformationRequest.InvalidInput exception)
    {
        String field = exception.field();
        if (field == null)
        {
            return invalidInput(Map.of());
        }
        String message = switch (field)
        {
            case "allergenName", "conditionName" -> "Enter a required name of at most 255 characters.";
            case "allergenType", "reactionSeverity" -> "Select a supported value.";
            case "onsetDate" -> "Enter a valid date in yyyy-MM-dd format.";
            case "reactionDescription", "notes" -> "Enter valid text.";
            case "note" -> "Enter valid note text of at most 500 characters.";
            case "isActive" -> "Enter true or false.";
            case "q" -> "Enter valid search text of at most 255 characters.";
            default -> null;
        };
        return invalidInput(message == null ? Map.of() : Map.of(field, message));
    }

    @ExceptionHandler({PatientListingService.InvalidQuery.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> invalidQuery()
    {
        return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> malformedRequest()
    {
        return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    @ExceptionHandler({AccessDeniedException.class, org.springframework.security.access.AccessDeniedException.class})
    ResponseEntity<ApiError> accessDenied()
    {
        return error(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Request denied.");
    }

    @ExceptionHandler({PatientCreationService.CabinetSelectionRequired.class,
                       CabinetAuthorizationService.CabinetSelectionRequired.class})
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return error(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED", "Select a cabinet before accessing patients.");
    }

    @ExceptionHandler(PatientDetailService.NotFound.class)
    ResponseEntity<ApiError> patientNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "PATIENT_NOT_FOUND", "Patient not found.");
    }

    @ExceptionHandler(ConsultationRepository.NotFound.class)
    ResponseEntity<ApiError> consultationNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "CONSULTATION_NOT_FOUND", "Consultation not found.");
    }

    @ExceptionHandler(PatientMedicalInformationRepository.AllergyNotFound.class)
    ResponseEntity<ApiError> allergyNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "PATIENT_ALLERGY_NOT_FOUND", "Allergy not found.");
    }

    @ExceptionHandler(PatientMedicalInformationRepository.ConditionNotFound.class)
    ResponseEntity<ApiError> conditionNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "PATIENT_CONDITION_NOT_FOUND", "Condition not found.");
    }

    @ExceptionHandler(PatientDeletionService.MedicalAlertNotFound.class)
    ResponseEntity<ApiError> medicalAlertNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "PATIENT_MEDICAL_ALERT_NOT_FOUND", "Medical alert not found.");
    }

    @ExceptionHandler(PatientDeletionService.ConfirmationRequired.class)
    ResponseEntity<ApiError> deletionConfirmationRequired()
    {
        return error(HttpStatus.PRECONDITION_REQUIRED, "DELETION_CONFIRMATION_REQUIRED", "Confirm chart deletion.");
    }

    @ExceptionHandler(PatientDeletionService.ConfirmationStale.class)
    ResponseEntity<ApiError> deletionConfirmationStale()
    {
        return error(HttpStatus.CONFLICT, "DELETION_CONFIRMATION_STALE", "Review and confirm chart deletion again.");
    }

    @ExceptionHandler(PatientDeletionService.HasAppointments.class)
    ResponseEntity<ApiError> patientHasAppointments()
    {
        return error(HttpStatus.CONFLICT, "PATIENT_HAS_APPOINTMENTS",
            "This patient cannot be deleted because appointment history exists.");
    }

    @ExceptionHandler(TenantDeletionReadiness.Unavailable.class)
    ResponseEntity<ApiError> deletionUnavailable()
    {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "DELETION_UNAVAILABLE", "Record deletion is unavailable.");
    }

    @ExceptionHandler(PatientDocumentFailure.class)
    ResponseEntity<ApiError> documentFailure(PatientDocumentFailure failure,
        jakarta.servlet.http.HttpServletResponse transport)
    {
        if (transport.isCommitted())
        {
            // Let the container abort the short fixed-length body instead of leaving a keep-alive client waiting.
            throw failure;
        }
        var response = ResponseEntity.status(failure.status()).header("Cache-Control", "no-store");
        if (failure.status() == 416 && failure.length() != null)
        {
            response.header("Content-Range", "bytes */" + failure.length());
        }
        return response.body(new ApiError(failure.code(), "Document operation could not be completed."));
    }

    @ExceptionHandler(com.docukore.cabinet.patient.document.DocumentStorageException.class)
    ResponseEntity<ApiError> documentStorageFailure(
        com.docukore.cabinet.patient.document.DocumentStorageException failure)
    {
        return switch (failure.code())
        {
            case INVALID_DOCUMENT -> error(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "DOCUMENT_TYPE_UNSUPPORTED", "Document content is invalid or unsupported.");
            case LENGTH_MISMATCH -> error(HttpStatus.BAD_REQUEST,
                "DOCUMENT_LENGTH_MISMATCH", "Document transfer is incomplete.");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND,
                "DOCUMENT_CONTENT_UNAVAILABLE", "Document content is unavailable.");
            case INVALID_RANGE -> error(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                "DOCUMENT_RANGE_INVALID", "Document range is invalid.");
            case WRITER_BUSY, SETTLEMENT_UNKNOWN -> error(HttpStatus.CONFLICT,
                "DOCUMENT_UPLOAD_PENDING", "Document transfer has not settled.");
            case UNAVAILABLE -> error(HttpStatus.SERVICE_UNAVAILABLE,
                "DOCUMENT_STORAGE_UNAVAILABLE", "Document storage is unavailable.");
        };
    }

    @ExceptionHandler(PatientCreationService.PhoneConflict.class)
    ResponseEntity<ApiError> phoneConflict()
    {
        return error(HttpStatus.CONFLICT, "PHONE_CONFLICT", "This phone number is already in use.");
    }

    @ExceptionHandler(PatientCreationService.NumberConflict.class)
    ResponseEntity<ApiError> numberConflict()
    {
        return error(HttpStatus.CONFLICT, "PATIENT_NUMBER_CONFLICT", "A patient number could not be allocated.");
    }

    @ExceptionHandler({DataAccessException.class, PersistenceException.class})
    ResponseEntity<ApiError> persistenceFailure()
    {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "UNAVAILABLE", "Please try again later.");
    }

    private static void addFieldError(Map<String, String> fieldErrors, String field)
    {
        if (field != null)
        {
            switch (field)
            {
                case "firstName", "familyName" ->
                    fieldErrors.put(field, "Enter a required name of at most 255 characters.");
                case "phone" ->
                    fieldErrors.put(field, "Enter a supported local or international phone of at most 255 characters.");
                case "dateOfBirth" ->
                    fieldErrors.put(field, "Enter a valid, nonfuture date in yyyy-MM-dd format.");
                case "consultationDate" ->
                    fieldErrors.put(field, "Enter a valid, nonfuture date and time with a UTC offset.");
                case "initialNote" ->
                    fieldErrors.put(field, "Enter a note of at most 10000 characters.");
                case "note" ->
                    fieldErrors.put(field, "Enter valid note text of at most 10000 characters.");
                case "motif", "symptoms", "medicalObservations", "clinicalExamination", "diagnosis", "treatment",
                     "recommendations", "followUp" ->
                    fieldErrors.put(field, "Enter valid text of at most 10000 characters.");
                case "bloodPressure" -> fieldErrors.put(field, "Enter valid text of at most 32 characters.");
                case "heartRate", "temperatureC", "weightKg" ->
                    fieldErrors.put(field, "Enter a number within the supported range and precision.");
                default ->
                {
                    // Never expose an unrecognized field name or a rejected value.
                }
            }
        }
    }

    private static ResponseEntity<ValidationError> invalidInput(Map<String, String> fieldErrors)
    {
        return ResponseEntity.badRequest().header("Cache-Control", "no-store")
            .body(new ValidationError("INVALID_INPUT", "Check the entered information.", Map.copyOf(fieldErrors)));
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message)
    {
        return ResponseEntity.status(status).header("Cache-Control", "no-store").body(new ApiError(code, message));
    }

    /**
     * Safe non-field API failure.
     *
     * @param code the stable failure code
     * @param message the fixed public explanation
     */
    record ApiError(String code, String message)
    {
    }

    /**
     * Safe validation failure with allowlisted field names and fixed messages.
     *
     * @param code the stable failure code
     * @param message the fixed public explanation
     * @param fieldErrors the invalid API fields, without rejected values
     */
    record ValidationError(String code, String message, Map<String, String> fieldErrors)
    {
    }
}

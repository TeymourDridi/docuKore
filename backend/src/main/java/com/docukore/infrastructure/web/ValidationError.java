package com.docukore.infrastructure.web;

import org.springframework.http.ResponseEntity;

import java.util.Map;

/**
 * Safe validation failure with allowlisted field names and fixed messages.
 *
 * @param code stable failure code
 * @param message fixed public explanation
 * @param fieldErrors invalid API fields without rejected values
 */
public record ValidationError(String code, String message, Map<String, String> fieldErrors)
{
    public ValidationError
    {
        fieldErrors = Map.copyOf(fieldErrors);
    }

    /**
     * Build the shared 400 validation response.
     *
     * @param fieldErrors allowlisted field names mapped to fixed messages
     * @return no-store validation response
     */
    public static ResponseEntity<ValidationError> response(Map<String, String> fieldErrors)
    {
        return ResponseEntity.badRequest().cacheControl(ApiError.NO_STORE)
            .body(new ValidationError("INVALID_INPUT", "Check the entered information.", fieldErrors));
    }

    /**
     * Fixed message for an allowlisted public form field.
     *
     * @param field public request field name
     * @return safe validation message, or null when the field must not be exposed
     */
    public static String fieldMessage(String field)
    {
        if (field == null)
        {
            return null;
        }
        return switch (field)
        {
            case "firstName", "familyName" -> "Enter a required name of at most 255 characters.";
            case "phone" -> "Enter a supported local or international phone of at most 255 characters.";
            case "dateOfBirth" -> "Enter a valid, nonfuture date in yyyy-MM-dd format.";
            case "consultationDate" -> "Enter a valid, nonfuture date and time with a UTC offset.";
            case "initialNote" -> "Enter a note of at most 10000 characters.";
            case "note" -> "Enter valid note text of at most 10000 characters.";
            case "motif", "symptoms", "medicalObservations", "clinicalExamination", "diagnosis", "treatment",
                 "recommendations", "followUp" -> "Enter valid text of at most 10000 characters.";
            case "bloodPressure" -> "Enter valid text of at most 32 characters.";
            case "heartRate", "temperatureC", "weightKg" ->
                "Enter a number within the supported range and precision.";
            default -> null;
        };
    }
}

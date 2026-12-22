package com.docukore.cabinet.patient.medical;

import com.docukore.infrastructure.web.ApiError;
import com.docukore.infrastructure.web.ValidationError;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** Medical information errors without exposing rejected values or persistence details. */
@RestControllerAdvice(assignableTypes = PatientMedicalInformationController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PatientMedicalInformationErrors
{
    @ExceptionHandler(InvalidMedicalInformationInput.class)
    ResponseEntity<ValidationError> invalidInput(InvalidMedicalInformationInput exception)
    {
        String field = exception.field();
        String message = fieldMessage(field);
        return ValidationError.response(message == null ? Map.of() : Map.of(field, message));
    }

    @ExceptionHandler(AllergyNotFound.class)
    ResponseEntity<ApiError> allergyNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "PATIENT_ALLERGY_NOT_FOUND", "Allergy not found.");
    }

    @ExceptionHandler(ConditionNotFound.class)
    ResponseEntity<ApiError> conditionNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "PATIENT_CONDITION_NOT_FOUND", "Condition not found.");
    }

    private static String fieldMessage(String field)
    {
        if (field == null)
        {
            return null;
        }
        return switch (field)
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
    }
}

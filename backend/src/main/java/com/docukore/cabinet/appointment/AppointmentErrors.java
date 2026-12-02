package com.docukore.cabinet.appointment;

import com.docukore.cabinet.access.AccessDeniedException;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import jakarta.persistence.PersistenceException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;

/** Appointment-scoped safe HTTP error mapping; rejected values and database details are never returned. */
@RestControllerAdvice(assignableTypes = AppointmentController.class)
public class AppointmentErrors
{
    /**
     * Convert public appointment validation failures to the stable safe response.
     *
     * @return fixed invalid-input response
     */
    @ExceptionHandler({AppointmentService.InvalidInput.class, HttpMessageNotReadableException.class,
                       MethodArgumentTypeMismatchException.class, MethodArgumentNotValidException.class})
    ResponseEntity<ApiError> invalidInput()
    {
        return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    /**
     * Preserve unauthenticated account-resolution failures as 401.
     *
     * @return fixed authentication response
     */
    @ExceptionHandler(AuthenticationCredentialsNotFoundException.class)
    ResponseEntity<ApiError> unauthenticated()
    {
        return error(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_FAILED", "Authentication failed.");
    }

    /**
     * Deny requests that lack an authorized cabinet permission.
     *
     * @return fixed access-denied response
     */
    @ExceptionHandler({AccessDeniedException.class, org.springframework.security.access.AccessDeniedException.class})
    ResponseEntity<ApiError> accessDenied()
    {
        return error(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Request denied.");
    }

    /**
     * Preserve the existing missing or ambiguous cabinet-selection behavior.
     *
     * @return fixed cabinet-selection response
     */
    @ExceptionHandler(CabinetAuthorizationService.CabinetSelectionRequired.class)
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return error(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED",
            "Select a cabinet before accessing appointments.");
    }

    /**
     * Distinguish unavailable/foreign appointment identity only by its generic safe 404.
     *
     * @return fixed appointment-not-found response
     */
    @ExceptionHandler(AppointmentService.NotFound.class)
    ResponseEntity<ApiError> appointmentNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND", "Appointment not found.");
    }

    /**
     * Retain the established generic patient not-found message for unknown and foreign targets.
     *
     * @return fixed patient-not-found response
     */
    @ExceptionHandler(AppointmentRepository.PatientNotFound.class)
    ResponseEntity<ApiError> patientNotFound()
    {
        return error(HttpStatus.NOT_FOUND, "PATIENT_NOT_FOUND", "Patient not found.");
    }

    /** @return fixed archived-patient scheduling conflict */
    @ExceptionHandler(AppointmentService.PatientUnavailable.class)
    ResponseEntity<ApiError> patientUnavailable()
    {
        return error(HttpStatus.CONFLICT, "PATIENT_UNAVAILABLE", "This patient is unavailable for scheduling.");
    }

    /** @return fixed interval-overlap conflict */
    @ExceptionHandler({AppointmentService.Conflict.class, AppointmentRepository.Conflict.class})
    ResponseEntity<ApiError> conflict()
    {
        return error(HttpStatus.CONFLICT, "APPOINTMENT_CONFLICT", "This appointment time is no longer available.");
    }

    /** @return fixed optimistic-version conflict */
    @ExceptionHandler({AppointmentService.Stale.class, AppointmentRepository.Stale.class})
    ResponseEntity<ApiError> stale()
    {
        return error(HttpStatus.CONFLICT, "APPOINTMENT_STALE", "Refresh this appointment and try again.");
    }

    /** @return fixed lifecycle transition conflict */
    @ExceptionHandler(AppointmentService.TransitionInvalid.class)
    ResponseEntity<ApiError> transitionInvalid()
    {
        return error(HttpStatus.CONFLICT, "APPOINTMENT_TRANSITION_INVALID",
            "This appointment transition is not available.");
    }

    /** @return fixed missing-timezone setup conflict */
    @ExceptionHandler(AppointmentRepository.SetupRequired.class)
    ResponseEntity<ApiError> setupRequired()
    {
        return error(HttpStatus.CONFLICT, "AGENDA_SETUP_REQUIRED", "An owner must set the agenda time zone.");
    }

    /** @return fixed locked-timezone conflict */
    @ExceptionHandler(AppointmentRepository.TimeZoneLocked.class)
    ResponseEntity<ApiError> timeZoneLocked()
    {
        return error(HttpStatus.CONFLICT, "AGENDA_TIME_ZONE_LOCKED",
            "The agenda time zone cannot change after an appointment is created.");
    }

    /**
     * Return only the choices allowed for the ambiguous appointment wall time.
     *
     * @param failure ambiguous wall-time failure
     * @return fixed conflict and safe valid-offset choices
     */
    @ExceptionHandler(AgendaTime.AmbiguousTimeException.class)
    ResponseEntity<AmbiguousTimeError> ambiguousTime(AgendaTime.AmbiguousTimeException failure)
    {
        return ResponseEntity.status(HttpStatus.CONFLICT).header("Cache-Control", "no-store")
            .body(new AmbiguousTimeError("APPOINTMENT_TIME_AMBIGUOUS",
                "Select one of the valid UTC offsets.",
                failure.validOffsets().stream().map(Object::toString).toList()));
    }

    /** @return fixed service-unavailable response for appointment storage */
    @ExceptionHandler({AppointmentRepository.Unavailable.class, DataAccessException.class,
                       PersistenceException.class, RuntimeException.class})
    ResponseEntity<ApiError> unavailable()
    {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "APPOINTMENTS_UNAVAILABLE",
            "Appointments are temporarily unavailable.");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message)
    {
        return ResponseEntity.status(status).header("Cache-Control", "no-store").body(new ApiError(code, message));
    }

    /**
     * Fixed appointment error response without rejected values or exception details.
     *
     * @param code stable public failure code
     * @param message fixed safe message
     */
    record ApiError(String code, String message)
    {
    }

    /**
     * Explicit valid-offset response for a repeated wall time.
     *
     * @param code stable public ambiguity code
     * @param message fixed safe message
     * @param validOffsets permitted offsets at the requested wall time
     */
    record AmbiguousTimeError(String code, String message, List<String> validOffsets)
    {
        AmbiguousTimeError
        {
            validOffsets = List.copyOf(validOffsets);
        }
    }
}

package com.docukore.cabinet.appointment;

import com.docukore.cabinet.access.CabinetSelectionRequired;
import com.docukore.infrastructure.web.ApiError;

import jakarta.persistence.PersistenceException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;

/** Appointment-scoped safe HTTP error mapping; rejected values and database details are never returned. */
@RestControllerAdvice(assignableTypes = AppointmentController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AppointmentErrors
{
    /**
     * Map invalid appointment input to a fixed public error.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(AppointmentService.InvalidInput.class)
    ResponseEntity<ApiError> invalidInput()
    {
        return ApiError.response(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "Check the entered information.");
    }

    /**
     * Require explicit cabinet selection for appointment operations.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(CabinetSelectionRequired.class)
    ResponseEntity<ApiError> cabinetSelectionRequired()
    {
        return ApiError.response(HttpStatus.CONFLICT, "CABINET_SELECTION_REQUIRED",
            "Select a cabinet before accessing appointments.");
    }

    /**
     * Map a missing appointment.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(AppointmentService.NotFound.class)
    ResponseEntity<ApiError> appointmentNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND", "Appointment not found.");
    }

    /**
     * Map a missing patient.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(AppointmentRepository.PatientNotFound.class)
    ResponseEntity<ApiError> patientNotFound()
    {
        return ApiError.response(HttpStatus.NOT_FOUND, "PATIENT_NOT_FOUND", "Patient not found.");
    }

    /**
     * Map an unavailable patient.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(AppointmentService.PatientUnavailable.class)
    ResponseEntity<ApiError> patientUnavailable()
    {
        return ApiError.response(HttpStatus.CONFLICT, "PATIENT_UNAVAILABLE",
            "This patient is unavailable for scheduling.");
    }

    /**
     * Map an appointment scheduling conflict.
     *
     * @return fixed public error response
     */
    @ExceptionHandler({AppointmentService.Conflict.class, AppointmentRepository.Conflict.class})
    ResponseEntity<ApiError> conflict()
    {
        return ApiError.response(HttpStatus.CONFLICT, "APPOINTMENT_CONFLICT",
            "This appointment time is no longer available.");
    }

    /**
     * Map a stale appointment update.
     *
     * @return fixed public error response
     */
    @ExceptionHandler({AppointmentService.Stale.class, AppointmentRepository.Stale.class})
    ResponseEntity<ApiError> stale()
    {
        return ApiError.response(HttpStatus.CONFLICT, "APPOINTMENT_STALE",
            "Refresh this appointment and try again.");
    }

    /**
     * Map an invalid appointment status transition.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(AppointmentService.TransitionInvalid.class)
    ResponseEntity<ApiError> transitionInvalid()
    {
        return ApiError.response(HttpStatus.CONFLICT, "APPOINTMENT_TRANSITION_INVALID",
            "This appointment transition is not available.");
    }

    /**
     * Require the agenda time zone to be configured.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(AppointmentRepository.SetupRequired.class)
    ResponseEntity<ApiError> setupRequired()
    {
        return ApiError.response(HttpStatus.CONFLICT, "AGENDA_SETUP_REQUIRED",
            "An owner must set the agenda time zone.");
    }

    /**
     * Map an attempt to change the locked agenda time zone.
     *
     * @return fixed public error response
     */
    @ExceptionHandler(AppointmentRepository.TimeZoneLocked.class)
    ResponseEntity<ApiError> timeZoneLocked()
    {
        return ApiError.response(HttpStatus.CONFLICT, "AGENDA_TIME_ZONE_LOCKED",
            "The agenda time zone cannot change after an appointment is created.");
    }

    /**
     * Return valid offsets for an ambiguous local appointment time.
     *
     * @param failure ambiguous local time failure
     * @return fixed public error response with valid offsets
     */
    @ExceptionHandler(AgendaTime.AmbiguousTimeException.class)
    ResponseEntity<AmbiguousTimeError> ambiguousTime(AgendaTime.AmbiguousTimeException failure)
    {
        return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(ApiError.NO_STORE)
            .body(new AmbiguousTimeError("APPOINTMENT_TIME_AMBIGUOUS",
                "Select one of the valid UTC offsets.",
                failure.validOffsets().stream().map(Object::toString).toList()));
    }

    /**
     * Map genuine appointment infrastructure unavailability without exposing details.
     *
     * @return fixed public error response
     */
    @ExceptionHandler({AppointmentRepository.Unavailable.class, DataAccessException.class,
                       PersistenceException.class, TransactionException.class})
    ResponseEntity<ApiError> unavailable()
    {
        return ApiError.response(HttpStatus.SERVICE_UNAVAILABLE, "APPOINTMENTS_UNAVAILABLE",
            "Appointments are temporarily unavailable.");
    }

    /**
     * Ambiguous local appointment time with the valid UTC offsets.
     *
     * @param code stable failure code
     * @param message fixed public explanation
     * @param validOffsets valid UTC offsets for the requested local time
     */
    record AmbiguousTimeError(String code, String message, List<String> validOffsets)
    {
        AmbiguousTimeError
        {
            validOffsets = List.copyOf(validOffsets);
        }
    }
}

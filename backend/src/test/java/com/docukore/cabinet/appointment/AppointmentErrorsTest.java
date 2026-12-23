package com.docukore.cabinet.appointment;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.sql.SQLException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Appointment advice keeps unexpected programming failures out of outage responses. */
class AppointmentErrorsTest
{
    /** Fictional internal failure detail that must never reach a public response. */
    private static final String PRIVATE = "fictional-private-appointment-failure";
    /** JSON reader for wire-format assertions. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Valid create payload so only the service failure determines the outcome. */
    private static final String REQUEST = """
        {"patientId":"11111111-1111-4111-8111-111111111111","localStart":"2024-12-12T09:00",
         "utcOffset":"+01:00","durationMinutes":30}
        """;

    @Test
    void unexpectedRuntimeFailureIsNotDisguisedAsServiceUnavailable() throws Exception
    {
        var service = mock(AppointmentService.class);
        when(service.create(any())).thenThrow(new IllegalStateException(PRIVATE));
        var mvc = mvc(service);

        assertThatThrownBy(() -> mvc.perform(post("/api/appointments").contentType(MediaType.APPLICATION_JSON)
            .content(REQUEST))).isInstanceOf(ServletException.class)
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .hasRootCauseMessage(PRIVATE);
    }

    @Test
    void persistenceUnavailabilityKeepsFixedPublicOutageContract() throws Exception
    {
        var service = mock(AppointmentService.class);
        when(service.create(any())).thenThrow(new TransientDataAccessResourceException(PRIVATE));
        var mvc = mvc(service);

        var response = mvc.perform(post("/api/appointments").contentType(MediaType.APPLICATION_JSON)
            .content(REQUEST)).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        var body = JSON.readTree(response.getContentAsByteArray());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message");
        assertThat(body.get("code").asString()).isEqualTo("APPOINTMENTS_UNAVAILABLE");
        assertThat(body.get("message").asString()).isEqualTo("Appointments are temporarily unavailable.");
        assertThat(response.getContentAsString()).doesNotContain(PRIVATE);
    }

    @ParameterizedTest
    @MethodSource("extractedPersistenceExceptions")
    void extractedPersistenceExceptionsKeepExactHttpStatusCodeAndMessage(RuntimeException failure,
        int expectedStatus, String expectedCode, String expectedMessage) throws Exception
    {
        var service = mock(AppointmentService.class);
        when(service.create(any())).thenThrow(failure);
        var mvc = mvc(service);

        var response = mvc.perform(post("/api/appointments").contentType(MediaType.APPLICATION_JSON)
            .content(REQUEST)).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(expectedStatus);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        var body = JSON.readTree(response.getContentAsByteArray());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message");
        assertThat(body.get("code").asString()).isEqualTo(expectedCode);
        assertThat(body.get("message").asString()).isEqualTo(expectedMessage);
        assertThat(response.getContentAsString()).doesNotContain(PRIVATE);
    }

    private static Stream<Arguments> extractedPersistenceExceptions()
    {
        return Stream.of(
            Arguments.of(new AppointmentPatientNotFound(), 404, "PATIENT_NOT_FOUND",
                "Patient not found."),
            Arguments.of(new AppointmentConflict(new SQLException(PRIVATE, "23P01")), 409, "APPOINTMENT_CONFLICT",
                "This appointment time is no longer available."),
            Arguments.of(new AppointmentStale(), 409, "APPOINTMENT_STALE",
                "Refresh this appointment and try again."),
            Arguments.of(new AppointmentService.Stale(), 409, "APPOINTMENT_STALE",
                "Refresh this appointment and try again."),
            Arguments.of(new AppointmentSetupRequired(), 409, "AGENDA_SETUP_REQUIRED",
                "An owner must set the agenda time zone."),
            Arguments.of(new AppointmentTimeZoneLocked(), 409, "AGENDA_TIME_ZONE_LOCKED",
                "The agenda time zone cannot change after an appointment is created."),
            Arguments.of(new AppointmentUnavailable(new SQLException(PRIVATE, "08006")), 503,
                "APPOINTMENTS_UNAVAILABLE", "Appointments are temporarily unavailable."));
    }

    private static MockMvc mvc(AppointmentService service)
    {
        return MockMvcBuilders.standaloneSetup(new AppointmentController(service))
            .setControllerAdvice(new AppointmentErrors()).build();
    }
}

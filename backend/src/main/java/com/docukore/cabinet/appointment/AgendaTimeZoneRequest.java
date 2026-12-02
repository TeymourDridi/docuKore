package com.docukore.cabinet.appointment;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Map;
import java.util.Set;

/**
 * Explicit cabinet agenda timezone selection without client-controlled tenant data.
 *
 * @param timeZone supported IANA region or explicit UTC
 */
public record AgendaTimeZoneRequest(String timeZone)
{
    /** The only accepted request property. */
    private static final Set<String> FIELDS = Set.of("timeZone");

    /**
     * Decode an explicit timezone and reject unknown fields or non-string values.
     *
     * @param fields supplied JSON properties
     * @return the typed timezone request
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static AgendaTimeZoneRequest fromJson(Map<String, Object> fields)
    {
        if (fields == null || !FIELDS.containsAll(fields.keySet()))
        {
            throw new AppointmentService.InvalidInput();
        }
        return new AgendaTimeZoneRequest(AppointmentInput.string(fields.get("timeZone")));
    }

    /** Validate the supported explicit Java region or UTC identifier. */
    public void validate()
    {
        AppointmentInput.text(timeZone, 255);
        try
        {
            AgendaTime.requireTimeZone(timeZone);
        } catch (IllegalArgumentException failure)
        {
            throw new AppointmentService.InvalidInput();
        }
    }

    @Override
    public String toString()
    {
        return "AgendaTimeZoneRequest[redacted]";
    }
}

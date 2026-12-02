package com.docukore.cabinet.appointment;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Create input containing only an immutable patient UUID and the requested appointment values.
 *
 * @param patientId existing patient UUID
 * @param localStart minute-precision cabinet wall time
 * @param utcOffset optional explicit valid offset
 * @param durationMinutes elapsed duration in minutes
 * @param reason optional scheduling reason
 * @param notes optional scheduling notes
 */
public record CreateAppointmentRequest(UUID patientId, String localStart, String utcOffset, Integer durationMinutes,
                                       String reason, String notes)
{
    /** The complete set of writable create properties. */
    private static final Set<String> FIELDS = Set.of(
        "patientId", "localStart", "utcOffset", "durationMinutes", "reason", "notes");

    /**
     * Decode only declared properties and reject scalar coercion and immutable/unknown fields.
     *
     * @param fields supplied JSON properties
     * @return typed create request
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static CreateAppointmentRequest fromJson(Map<String, Object> fields)
    {
        if (fields == null || !FIELDS.containsAll(fields.keySet()))
        {
            throw new AppointmentService.InvalidInput();
        }
        Object duration = fields.get("durationMinutes");
        Integer minutes = duration == null ? null : AppointmentInput.requireDuration(duration);
        return new CreateAppointmentRequest(AppointmentInput.uuid(fields.get("patientId")),
            AppointmentInput.string(fields.get("localStart")), AppointmentInput.string(fields.get("utcOffset")),
            minutes, AppointmentInput.string(fields.get("reason")), AppointmentInput.string(fields.get("notes")));
    }

    /** Validate required values and the public text/time limits before service execution. */
    public void validate()
    {
        if (patientId == null)
        {
            throw new AppointmentService.InvalidInput();
        }
        AppointmentInput.localStart(localStart);
        AppointmentInput.utcOffset(utcOffset);
        AppointmentInput.requireDuration(durationMinutes);
        AppointmentInput.text(reason, 255);
        AppointmentInput.text(notes, 2000);
    }

    @Override
    public String toString()
    {
        return "CreateAppointmentRequest[redacted]";
    }
}

package com.docukore.cabinet.appointment;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Presence-aware PATCH document; omitted fields and explicit nullable-text clears remain distinct.
 *
 * @param fields the supplied JSON properties, including explicit null values
 */
public record UpdateAppointmentRequest(Map<String, Object> fields)
{
    /** Only mutable appointment properties can be supplied. */
    private static final Set<String> EDITABLE = Set.of(
        "version", "localStart", "utcOffset", "durationMinutes", "reason", "notes");

    /**
     * Preserve supplied key presence and values for explicit PATCH semantics.
     *
     * @param fields supplied JSON properties
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public UpdateAppointmentRequest
    {
        if (fields == null)
        {
            throw new AppointmentService.InvalidInput();
        }
        fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    /**
     * Whether this document explicitly contains a mutable property.
     *
     * @param field public property name
     * @return whether it was supplied
     */
    public boolean has(String field)
    {
        return fields.containsKey(field);
    }

    /** @return the required positive optimistic-lock version */
    public long version()
    {
        return AppointmentInput.requireVersion(fields.get("version"));
    }

    /** @return the supplied local start, or null when omitted */
    public String localStart()
    {
        return AppointmentInput.string(fields.get("localStart"));
    }

    /** @return the supplied explicit UTC offset, or null when omitted */
    public String utcOffset()
    {
        return AppointmentInput.string(fields.get("utcOffset"));
    }

    /** @return the supplied duration, or null when omitted */
    public Integer durationMinutes()
    {
        Object value = fields.get("durationMinutes");
        return value == null ? null : AppointmentInput.requireDuration(value);
    }

    /** @return the supplied optional reason, or null when omitted or explicitly cleared */
    public String reason()
    {
        return AppointmentInput.string(fields.get("reason"));
    }

    /** @return the supplied optional notes, or null when omitted or explicitly cleared */
    public String notes()
    {
        return AppointmentInput.string(fields.get("notes"));
    }

    /** Validate all supplied keys, strict JSON types, time coupling and text limits. */
    public void validate()
    {
        if (!EDITABLE.containsAll(fields.keySet()))
        {
            throw new AppointmentService.InvalidInput();
        }
        version();
        if (has("localStart"))
        {
            AppointmentInput.localStart(localStart());
        }
        if (has("utcOffset"))
        {
            if (!has("localStart"))
            {
                throw new AppointmentService.InvalidInput();
            }
            AppointmentInput.utcOffset(utcOffset());
        }
        if (has("durationMinutes"))
        {
            AppointmentInput.requireDuration(fields.get("durationMinutes"));
        }
        if (has("reason"))
        {
            AppointmentInput.text(reason(), 255);
        }
        if (has("notes"))
        {
            AppointmentInput.text(notes(), 2000);
        }
    }

    @Override
    public String toString()
    {
        return "UpdateAppointmentRequest[redacted]";
    }
}

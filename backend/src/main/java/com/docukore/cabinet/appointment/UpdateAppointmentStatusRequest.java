package com.docukore.cabinet.appointment;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Map;
import java.util.Set;

/**
 * Status transition input with optimistic concurrency and an optional cancellation explanation.
 *
 * @param version expected current appointment version
 * @param status requested lifecycle status
 * @param cancellationReason optional explanation for cancellation only
 */
public record UpdateAppointmentStatusRequest(Long version, AppointmentStatus status, String cancellationReason)
{
    /** Writable properties in this command. */
    private static final Set<String> FIELDS = Set.of("version", "status", "cancellationReason");

    /**
     * Decode the command without string/number coercion or accepting unknown keys.
     *
     * @param fields supplied JSON properties
     * @return typed status command
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static UpdateAppointmentStatusRequest fromJson(Map<String, Object> fields)
    {
        if (fields == null || !FIELDS.containsAll(fields.keySet()))
        {
            throw new AppointmentService.InvalidInput();
        }
        Object suppliedVersion = fields.get("version");
        Long parsedVersion = suppliedVersion == null ? null : AppointmentInput.requireVersion(suppliedVersion);
        Object suppliedStatus = fields.get("status");
        AppointmentStatus parsedStatus = null;
        if (suppliedStatus != null)
        {
            String name = AppointmentInput.string(suppliedStatus);
            try
            {
                parsedStatus = AppointmentStatus.valueOf(name);
            } catch (IllegalArgumentException failure)
            {
                throw new AppointmentService.InvalidInput();
            }
        }
        if (fields.containsKey("cancellationReason") && parsedStatus != AppointmentStatus.CANCELLED)
        {
            throw new AppointmentService.InvalidInput();
        }
        return new UpdateAppointmentStatusRequest(parsedVersion, parsedStatus,
            AppointmentInput.string(fields.get("cancellationReason")));
    }

    /** Validate required fields and cancellation-only optional data. */
    public void validate()
    {
        AppointmentInput.requireVersion(version);
        if (status == null)
        {
            throw new AppointmentService.InvalidInput();
        }
        AppointmentInput.text(cancellationReason, 255);
        if (status != AppointmentStatus.CANCELLED && cancellationReason != null)
        {
            throw new AppointmentService.InvalidInput();
        }
    }

    @Override
    public String toString()
    {
        return "UpdateAppointmentStatusRequest[redacted]";
    }
}

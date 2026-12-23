package com.docukore.cabinet.appointment;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Append-only appointment lifecycle event projection.
 *
 * @param id event identifier
 * @param appointmentId appointment identifier
 * @param version appointment version represented by this event
 * @param eventKind allowlisted lifecycle event kind
 * @param actorId authenticated actor identifier
 * @param actorRole authenticated actor role
 * @param occurredAt event timestamp
 * @param previousStartsAt previous appointment start, or null for creation
 * @param previousEndsAt previous appointment end, or null for creation
 * @param previousStatus previous status, or null for creation
 * @param newStartsAt resulting appointment start
 * @param newEndsAt resulting appointment end
 * @param newStatus resulting appointment status
 * @param changedFields allowlisted changed appointment field names
 */
record AppointmentEvent(
    UUID id,
    UUID appointmentId,
    long version,
    String eventKind,
    UUID actorId,
    String actorRole,
    Instant occurredAt,
    Instant previousStartsAt,
    Instant previousEndsAt,
    AppointmentStatus previousStatus,
    Instant newStartsAt,
    Instant newEndsAt,
    AppointmentStatus newStatus,
    List<String> changedFields)
{
    AppointmentEvent
    {
        changedFields = List.copyOf(changedFields);
    }
}

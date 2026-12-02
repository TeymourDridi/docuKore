package com.docukore.cabinet.appointment;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Bounded append-only lifecycle history for one appointment.
 *
 * @param content immutable history events in descending version order
 * @param page requested zero-based page
 * @param size requested page size
 * @param totalElements total event count
 * @param totalPages total matching pages
 */
public record AppointmentHistoryResponse(
    List<Event> content,
    int page,
    int size,
    long totalElements,
    int totalPages)
{
    public AppointmentHistoryResponse
    {
        content = List.copyOf(content);
    }

    /**
     * One immutable scheduling or lifecycle mutation event.
     *
     * @param id event UUID
     * @param appointmentId parent appointment UUID
     * @param version resulting appointment version
     * @param eventKind allowlisted operation kind
     * @param actorId trusted actor UUID
     * @param actorRole trusted cabinet role
     * @param occurredAt mutation instant
     * @param previousStartsAt prior start, or null for creation
     * @param previousEndsAt prior end, or null for creation
     * @param previousStatus prior status, or null for creation
     * @param newStartsAt resulting start
     * @param newEndsAt resulting end
     * @param newStatus resulting status
     * @param changedFields allowlisted property names without values
     */
    public record Event(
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
        public Event
        {
            changedFields = List.copyOf(changedFields);
        }
    }
}

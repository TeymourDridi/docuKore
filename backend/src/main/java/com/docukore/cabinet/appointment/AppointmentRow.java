package com.docukore.cabinet.appointment;

import java.time.Instant;
import java.util.UUID;

/**
 * Complete appointment projection joined to current patient identity and contact data.
 *
 * @param id appointment identifier
 * @param patientId immutable patient identifier
 * @param patientNumber current patient number
 * @param firstName current legal given name
 * @param familyName current legal family name
 * @param phone current normalized phone or null
 * @param startsAt inclusive appointment start
 * @param endsAt exclusive appointment end
 * @param durationMinutes elapsed appointment duration
 * @param status persisted appointment status
 * @param reason optional appointment reason
 * @param notes optional appointment notes
 * @param cancellationReason optional cancellation reason
 * @param version optimistic-lock version
 * @param createdAt appointment creation timestamp
 * @param updatedAt latest appointment update timestamp
 * @param createdBy creating actor identifier
 * @param updatedBy latest updating actor identifier
 */
record AppointmentRow(
    UUID id,
    UUID patientId,
    String patientNumber,
    String firstName,
    String familyName,
    String phone,
    Instant startsAt,
    Instant endsAt,
    int durationMinutes,
    AppointmentStatus status,
    String reason,
    String notes,
    String cancellationReason,
    long version,
    Instant createdAt,
    Instant updatedAt,
    UUID createdBy,
    UUID updatedBy)
{
}

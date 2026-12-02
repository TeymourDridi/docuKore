package com.docukore.cabinet.appointment;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Detailed appointment representation with current patient directory identity.
 *
 * @param id appointment UUID
 * @param patient current patient summary
 * @param startsAt inclusive appointment start instant
 * @param endsAt exclusive appointment end instant
 * @param localStart cabinet-local minute-precision start
 * @param utcOffset selected offset at the appointment start
 * @param durationMinutes elapsed appointment duration
 * @param status current lifecycle status
 * @param version optimistic-lock version
 * @param createdAt creation timestamp
 * @param updatedAt latest effective update timestamp
 * @param timeZone cabinet region used to resolve local time
 * @param allowedNextStatuses currently permitted lifecycle transitions
 * @param reason optional appointment reason
 * @param notes optional appointment notes
 * @param cancellationReason optional cancellation explanation
 */
public record AppointmentResponse(
    UUID id,
    PatientSummary patient,
    Instant startsAt,
    Instant endsAt,
    String localStart,
    String utcOffset,
    int durationMinutes,
    AppointmentStatus status,
    long version,
    Instant createdAt,
    Instant updatedAt,
    String timeZone,
    List<AppointmentStatus> allowedNextStatuses,
    String reason,
    String notes,
    String cancellationReason)
{
    /**
     * Current patient directory identity shown by the scheduling UI.
     *
     * @param id immutable patient UUID
     * @param patientNumber current patient number
     * @param firstName nullable current given name
     * @param familyName nullable current family name
     * @param phone nullable current phone
     */
    public record PatientSummary(UUID id, String patientNumber, String firstName, String familyName, String phone)
    {
    }

    public AppointmentResponse
    {
        allowedNextStatuses = List.copyOf(allowedNextStatuses);
    }
}

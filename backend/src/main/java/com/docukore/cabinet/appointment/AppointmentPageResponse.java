package com.docukore.cabinet.appointment;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Bounded cabinet-day appointment page with backend-resolved civil-day boundaries.
 *
 * @param content agenda rows without free-text detail fields
 * @param page requested zero-based page
 * @param size requested page size
 * @param totalElements total overlapping appointments
 * @param totalPages total matching pages
 * @param date requested cabinet civil date
 * @param timeZone cabinet region used to resolve the day
 * @param dayStart inclusive UTC day boundary
 * @param dayEnd exclusive UTC day boundary
 */
public record AppointmentPageResponse(
    List<Row> content,
    int page,
    int size,
    long totalElements,
    int totalPages,
    LocalDate date,
    String timeZone,
    Instant dayStart,
    Instant dayEnd)
{
    public AppointmentPageResponse
    {
        content = List.copyOf(content);
    }

    /**
     * Agenda row deliberately omits free-text detail fields.
     *
     * @param id appointment UUID
     * @param patient current patient directory summary
     * @param startsAt inclusive appointment start
     * @param endsAt exclusive appointment end
     * @param localStart cabinet-local minute-precision start
     * @param utcOffset selected start offset
     * @param durationMinutes elapsed appointment duration
     * @param status current lifecycle status
     * @param version optimistic-lock version
     * @param createdAt creation timestamp
     * @param updatedAt latest effective update timestamp
     * @param timeZone cabinet agenda region
     * @param allowedNextStatuses currently permitted transitions
     */
    public record Row(
        UUID id,
        AppointmentResponse.PatientSummary patient,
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
        List<AppointmentStatus> allowedNextStatuses)
    {
        public Row
        {
            allowedNextStatuses = List.copyOf(allowedNextStatuses);
        }

        /** Convert a detailed response without exposing its optional free-text values. */
        public static Row from(AppointmentResponse response)
        {
            return new Row(response.id(), response.patient(), response.startsAt(), response.endsAt(),
                response.localStart(), response.utcOffset(), response.durationMinutes(), response.status(),
                response.version(), response.createdAt(), response.updatedAt(), response.timeZone(),
                response.allowedNextStatuses());
        }
    }
}

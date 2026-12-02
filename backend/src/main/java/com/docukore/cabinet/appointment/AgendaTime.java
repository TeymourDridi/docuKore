package com.docukore.cabinet.appointment;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Resolves cabinet wall times explicitly, without consulting the JVM's default time zone.
 */
final class AgendaTime
{
    /** Exact local-start wire format, excluding seconds, offsets and expanded years. */
    private static final Pattern LOCAL_START_PATTERN =
            Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}");

    /** Strict proleptic calendar parsing for minute-precision local starts. */
    private static final DateTimeFormatter LOCAL_START_FORMAT = DateTimeFormatter
            .ofPattern("uuuu-MM-dd'T'HH:mm", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

    /** Exact civil-date wire format, excluding expanded years and date-time suffixes. */
    private static final Pattern DATE_PATTERN = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private AgendaTime()
    {
        // Static temporal policy only.
    }

    /**
     * Validates a local start and selects only an offset valid in the explicit cabinet zone.
     *
     * @param localStart the exact yyyy-MM-dd'T'HH:mm cabinet wall time
     * @param utcOffset an optional Java UTC offset; required when the wall time is ambiguous
     * @param timeZone a Java-supported IANA region identifier or UTC
     * @param durationMinutes the elapsed duration, 5 through 240 in multiples of five
     * @return the exact start, elapsed end and selected start offset
     * @throws AmbiguousTimeException if an overlap requires an explicit offset choice
     * @throws IllegalArgumentException if any supplied value is invalid or the local time does not exist
     */
    static ResolvedTime resolve(String localStart, String utcOffset, String timeZone, int durationMinutes)
    {
        if (durationMinutes < 5 || durationMinutes > 240 || durationMinutes % 5 != 0)
        {
            throw new IllegalArgumentException("Appointment duration must be 5 to 240 minutes in multiples of five.");
        }

        ZoneId zone = requireTimeZone(timeZone);
        LocalDateTime local = parseLocalStart(localStart);
        List<ZoneOffset> validOffsets = zone.getRules().getValidOffsets(local);
        if (validOffsets.isEmpty())
        {
            throw new IllegalArgumentException("Appointment local time does not exist in the cabinet time zone.");
        }

        ZoneOffset offset;
        if (utcOffset != null)
        {
            offset = parseOffset(utcOffset);
            if (!validOffsets.contains(offset))
            {
                throw new IllegalArgumentException("Appointment UTC offset is not valid for the cabinet local time.");
            }
        } else if (validOffsets.size() > 1)
        {
            throw new AmbiguousTimeException(validOffsets);
        } else
        {
            offset = validOffsets.get(0);
        }

        Instant startsAt = local.toInstant(offset);
        return new ResolvedTime(startsAt, startsAt.plus(durationMinutes, ChronoUnit.MINUTES), offset);
    }

    /**
     * Resolves each civil midnight independently, respecting gaps, overlaps and skipped dates.
     *
     * @param date the exact yyyy-MM-dd cabinet date
     * @param timeZone a Java-supported IANA region identifier or UTC
     * @return half-open day boundaries; equal boundaries identify a skipped civil date
     * @throws IllegalArgumentException if the date or zone is invalid
     */
    static DayBoundaries dayBoundaries(String date, String timeZone)
    {
        ZoneId zone = requireTimeZone(timeZone);
        LocalDate localDate = parseDate(date);
        return new DayBoundaries(localDate.atStartOfDay(zone).toInstant(),
                localDate.plusDays(1).atStartOfDay(zone).toInstant());
    }

    /**
     * Accepts explicit database-backed region identifiers, not numeric or fixed pseudo-zone IDs.
     * A region remains valid when it has no daylight-saving transitions; its rules are not normalized.
     *
     * @param timeZone the cabinet's explicitly selected zone identifier
     * @return the supported region or explicit UTC zone
     * @throws IllegalArgumentException if the identifier is missing, unknown or not a region or UTC
     */
    static ZoneId requireTimeZone(String timeZone)
    {
        if (timeZone == null || (!timeZone.equals("UTC")
                && (!timeZone.contains("/") || timeZone.startsWith("Etc/") || timeZone.startsWith("SystemV/")))
                || !ZoneId.getAvailableZoneIds().contains(timeZone))
        {
            throw new IllegalArgumentException("Agenda time zone must be a supported IANA region or UTC.");
        }
        try
        {
            return ZoneId.of(timeZone);
        } catch (DateTimeException failure)
        {
            throw new IllegalArgumentException("Agenda time zone must be a supported IANA region or UTC.");
        }
    }

    private static LocalDateTime parseLocalStart(String localStart)
    {
        if (localStart == null || !LOCAL_START_PATTERN.matcher(localStart).matches())
        {
            throw new IllegalArgumentException("Appointment local start must be a valid minute-precision time.");
        }
        try
        {
            return LocalDateTime.parse(localStart, LOCAL_START_FORMAT);
        } catch (DateTimeException failure)
        {
            throw new IllegalArgumentException("Appointment local start must be a valid minute-precision time.");
        }
    }

    private static LocalDate parseDate(String date)
    {
        if (date == null || !DATE_PATTERN.matcher(date).matches())
        {
            throw new IllegalArgumentException("Agenda date must be a valid calendar date.");
        }
        try
        {
            return LocalDate.parse(date, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeException failure)
        {
            throw new IllegalArgumentException("Agenda date must be a valid calendar date.");
        }
    }

    private static ZoneOffset parseOffset(String utcOffset)
    {
        try
        {
            return ZoneOffset.of(utcOffset);
        } catch (DateTimeException failure)
        {
            throw new IllegalArgumentException("Appointment UTC offset must be valid.");
        }
    }

    /**
     * Validated appointment instants and the selected start offset.
     *
     * @param startsAt the inclusive start instant
     * @param endsAt the exclusive end instant after the elapsed duration
     * @param utcOffset the valid offset selected for the local start
     */
    record ResolvedTime(Instant startsAt, Instant endsAt, ZoneOffset utcOffset)
    {
    }

    /**
     * Cabinet civil-day interval, which can be shorter, longer or empty compared with 24 hours.
     *
     * @param dayStart the inclusive earliest valid instant for the date
     * @param dayEnd the exclusive earliest valid instant for the following date
     */
    record DayBoundaries(Instant dayStart, Instant dayEnd)
    {
        /**
         * Identifies a skipped date, which must not be passed to a nonempty-interval overlap query.
         *
         * @return whether the civil date has no instants
         */
        boolean isEmpty()
        {
            return dayStart.equals(dayEnd);
        }
    }

    /**
     * Signals that the caller must select one of the valid offsets before resolving an appointment.
     */
    static final class AmbiguousTimeException extends IllegalArgumentException
    {
        /** Serialization identity for this safe domain exception. */
        private static final long serialVersionUID = 1L;

        /** Immutable offset choices in the zone rules' earlier-to-later order. */
        private final List<ZoneOffset> validOffsets;

        private AmbiguousTimeException(List<ZoneOffset> validOffsets)
        {
            super("Appointment local time is ambiguous; select a valid UTC offset.");
            this.validOffsets = List.copyOf(validOffsets);
        }

        /**
         * Returns the valid choices without exposing the submitted local time or zone.
         *
         * @return immutable valid UTC offset choices
         */
        List<ZoneOffset> validOffsets()
        {
            return validOffsets;
        }
    }
}

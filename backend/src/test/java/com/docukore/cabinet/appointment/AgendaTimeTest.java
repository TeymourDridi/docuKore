package com.docukore.cabinet.appointment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Deterministic tests for cabinet wall-time resolution and civil-day boundaries.
 */
class AgendaTimeTest
{
    @Test
    void resolvesLocalMinuteInExplicitCabinetZone()
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2026-12-01T09:15", null, "Africa/Tunis", 30);

        assertEquals(Instant.parse("2026-12-01T08:15:00Z"), result.startsAt());
        assertEquals(Instant.parse("2026-12-01T08:45:00Z"), result.endsAt());
        assertEquals(ZoneOffset.ofHours(1), result.utcOffset());
    }

    @Test
    void acceptsExplicitUtcAndValidLeapDate()
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2024-02-29T09:15", "Z", "UTC", 30);

        assertEquals(Instant.parse("2024-02-29T09:15:00Z"), result.startsAt());
        assertEquals(ZoneOffset.UTC, result.utcOffset());
        assertEquals(ZoneId.of("UTC"), AgendaTime.requireTimeZone("UTC"));
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 15, 30, 60, 235, 240})
    void acceptsBoundedFiveMinuteDurations(int durationMinutes)
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2026-12-01T09:15", null, "UTC", durationMinutes);

        assertEquals(Duration.ofMinutes(durationMinutes), Duration.between(result.startsAt(), result.endsAt()));
    }

    @ParameterizedTest
    @ValueSource(ints = {-5, 0, 1, 4, 6, 239, 241, 245, Integer.MAX_VALUE})
    void rejectsInvalidDuration(int durationMinutes)
    {
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-12-01T09:15", null, "UTC", durationMinutes));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"2026-02-29T09:15", "2026-04-31T09:15", "2026-12-01T24:00",
                            "2026-12-01T09:15:00", "2026-12-01T09:15:01", "2026-12-01T09:15:00.1",
                            "2026-12-01T09:15Z", "2026-12-01T09:15+01:00", "2026-12-01 09:15",
                            "2026-12-01t09:15", "2026-12-1T09:15", "2026-12-01T9:15",
                            " 2026-12-01T09:15", "+10000-12-01T09:15", "FictionalTimeCanary"})
    void rejectsMalformedOrNonMinuteLocalStart(String localStart)
    {
        assertThrows(IllegalArgumentException.class, () -> AgendaTime.resolve(localStart, null, "UTC", 30));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"Fictional/Unknown", "Europe/paris", " Europe/Paris", "Europe/Paris ",
                            "+01:00", "-05:00", "Z", "UTC+01:00", "GMT+02:00", "UT+01:00",
                            "GMT", "UT", "GMT0", "EST", "Etc/GMT+1", "Etc/GMT", "Etc/UTC",
                            "SystemV/EST5", "FictionalZoneCanary"})
    void rejectsMissingUnknownOrFixedPseudoTimeZone(String timeZone)
    {
        assertThrows(IllegalArgumentException.class, () -> AgendaTime.requireTimeZone(timeZone));
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-12-01T09:15", null, timeZone, 30));
        assertThrows(IllegalArgumentException.class, () -> AgendaTime.dayBoundaries("2026-12-01", timeZone));
    }

    @Test
    void acceptsRegionWithoutDaylightSavingAndDoesNotNormalizeItsIdentifier()
    {
        assertEquals(ZoneId.of("Africa/Abidjan"), AgendaTime.requireTimeZone("Africa/Abidjan"));
        assertEquals(ZoneId.of("Antarctica/DumontDUrville"),
                AgendaTime.requireTimeZone("Antarctica/DumontDUrville"));
    }

    @Test
    void rejectsSpringDstGapInsteadOfMovingAppointmentForward()
    {
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-03-29T02:30", null, "Europe/Paris", 30));
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-03-29T02:30", "+01:00", "Europe/Paris", 30));
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-03-29T02:30", "+02:00", "Europe/Paris", 30));
    }

    @Test
    void exposesImmutableValidOffsetsForAmbiguousTime()
    {
        AgendaTime.AmbiguousTimeException failure = assertThrows(AgendaTime.AmbiguousTimeException.class,
                () -> AgendaTime.resolve("2026-10-25T02:30", null, "Europe/Paris", 30));

        assertEquals(List.of(ZoneOffset.ofHours(2), ZoneOffset.ofHours(1)), failure.validOffsets());
        assertThrows(UnsupportedOperationException.class, () -> failure.validOffsets().clear());
    }

    @Test
    void resolvesEitherValidOffsetDuringAutumnOverlap()
    {
        AgendaTime.ResolvedTime earlier = AgendaTime.resolve("2026-10-25T02:30", "+02:00", "Europe/Paris", 30);
        AgendaTime.ResolvedTime later = AgendaTime.resolve("2026-10-25T02:30", "+01:00", "Europe/Paris", 30);

        assertEquals(Instant.parse("2026-10-25T00:30:00Z"), earlier.startsAt());
        assertEquals(Instant.parse("2026-10-25T01:30:00Z"), later.startsAt());
        assertEquals(ZoneOffset.ofHours(2), earlier.utcOffset());
        assertEquals(ZoneOffset.ofHours(1), later.utcOffset());
        assertEquals(Duration.ofHours(1), Duration.between(earlier.startsAt(), later.startsAt()));
    }

    @Test
    void rejectsOffsetOutsideOverlapChoicesRatherThanReportingAmbiguity()
    {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-10-25T02:30", "+03:00", "Europe/Paris", 30));

        assertFalse(failure instanceof AgendaTime.AmbiguousTimeException);
    }

    @Test
    void validatesSuppliedOffsetEvenForUnambiguousTime()
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2026-12-01T09:15", "+01:00", "Europe/Paris", 30);

        assertEquals(Instant.parse("2026-12-01T08:15:00Z"), result.startsAt());
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-12-01T09:15", "+02:00", "Europe/Paris", 30));
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-12-01T09:15", "+01:00", "UTC", 30));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "invalid", "+19:00", "+01:60", "+01:00junk", "Europe/Paris"})
    void rejectsMalformedSuppliedOffset(String utcOffset)
    {
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-12-01T09:15", utcOffset, "Europe/Paris", 30));
    }

    @Test
    void addsElapsedMinutesAcrossSpringTransition()
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2026-03-29T01:45", null, "Europe/Paris", 30);

        assertEquals(Instant.parse("2026-03-29T01:15:00Z"), result.endsAt());
        assertEquals(LocalDateTime.parse("2026-03-29T03:15"),
                result.endsAt().atZone(ZoneId.of("Europe/Paris")).toLocalDateTime());
        assertEquals(Duration.ofMinutes(30), Duration.between(result.startsAt(), result.endsAt()));
    }

    @Test
    void addsElapsedMinutesAcrossAutumnTransition()
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2026-10-25T02:45", "+02:00", "Europe/Paris", 30);

        assertEquals(Instant.parse("2026-10-25T01:15:00Z"), result.endsAt());
        assertEquals(LocalDateTime.parse("2026-10-25T02:15"),
                result.endsAt().atZone(ZoneId.of("Europe/Paris")).toLocalDateTime());
        assertEquals(Duration.ofMinutes(30), Duration.between(result.startsAt(), result.endsAt()));
    }

    @Test
    void preservesCrossMidnightEndWithoutClamping()
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2026-12-01T23:45", null, "Africa/Tunis", 60);

        assertEquals(Instant.parse("2026-12-01T22:45:00Z"), result.startsAt());
        assertEquals(Instant.parse("2026-12-01T23:45:00Z"), result.endsAt());
        assertEquals(LocalDateTime.parse("2026-12-02T00:45"),
                result.endsAt().atZone(ZoneId.of("Africa/Tunis")).toLocalDateTime());
    }

    @Test
    void exactMidnightEndEqualsNextDayExclusiveBoundary()
    {
        AgendaTime.ResolvedTime result = AgendaTime.resolve("2026-12-01T23:30", null, "Africa/Tunis", 30);
        AgendaTime.DayBoundaries current = AgendaTime.dayBoundaries("2026-12-01", "Africa/Tunis");
        AgendaTime.DayBoundaries next = AgendaTime.dayBoundaries("2026-12-02", "Africa/Tunis");

        assertEquals(current.dayEnd(), result.endsAt());
        assertEquals(next.dayStart(), result.endsAt());
        assertFalse(result.endsAt().isAfter(next.dayStart()));
    }

    @Test
    void computesTwentyThreeHourSpringDay()
    {
        AgendaTime.DayBoundaries result = AgendaTime.dayBoundaries("2026-03-29", "Europe/Paris");

        assertEquals(Instant.parse("2026-03-28T23:00:00Z"), result.dayStart());
        assertEquals(Instant.parse("2026-03-29T22:00:00Z"), result.dayEnd());
        assertEquals(Duration.ofHours(23), Duration.between(result.dayStart(), result.dayEnd()));
        assertFalse(result.isEmpty());
    }

    @Test
    void computesTwentyFiveHourAutumnDay()
    {
        AgendaTime.DayBoundaries result = AgendaTime.dayBoundaries("2026-10-25", "Europe/Paris");

        assertEquals(Instant.parse("2026-10-24T22:00:00Z"), result.dayStart());
        assertEquals(Instant.parse("2026-10-25T23:00:00Z"), result.dayEnd());
        assertEquals(Duration.ofHours(25), Duration.between(result.dayStart(), result.dayEnd()));
        assertFalse(result.isEmpty());
    }

    @Test
    void utcDayUsesExplicitUtcMidnights()
    {
        AgendaTime.DayBoundaries result = AgendaTime.dayBoundaries("2026-12-01", "UTC");

        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), result.dayStart());
        assertEquals(Instant.parse("2026-12-02T00:00:00Z"), result.dayEnd());
    }

    @Test
    void resolvesMidnightGapToFirstValidTimeOfDay()
    {
        AgendaTime.DayBoundaries result = AgendaTime.dayBoundaries("2018-11-04", "America/Sao_Paulo");

        assertEquals(Instant.parse("2018-11-04T03:00:00Z"), result.dayStart());
        assertEquals(Instant.parse("2018-11-05T02:00:00Z"), result.dayEnd());
        assertEquals(Duration.ofHours(23), Duration.between(result.dayStart(), result.dayEnd()));
    }

    @Test
    void skippedApiaCivilDateHasEqualBoundariesAndIsEmpty()
    {
        AgendaTime.DayBoundaries result = AgendaTime.dayBoundaries("2011-12-30", "Pacific/Apia");
        AgendaTime.DayBoundaries next = AgendaTime.dayBoundaries("2011-12-31", "Pacific/Apia");

        assertEquals(Instant.parse("2011-12-30T10:00:00Z"), result.dayStart());
        assertEquals(result.dayStart(), result.dayEnd());
        assertEquals(next.dayStart(), result.dayEnd());
        assertTrue(result.isEmpty());
        assertFalse(next.isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2011-12-30T12:00", null, "Pacific/Apia", 30));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"2026-02-29", "2026-04-31", "2026-13-01", "2026-12-1", "2026-12-01T00:00",
                            " 2026-12-01", "+10000-12-01", "FictionalDateCanary"})
    void rejectsMalformedCivilDate(String date)
    {
        assertThrows(IllegalArgumentException.class, () -> AgendaTime.dayBoundaries(date, "UTC"));
    }

    @Test
    @ResourceLock("java.util.TimeZone.default")
    void cabinetInstantsAndDatesDoNotDependOnSystemZone()
    {
        TimeZone original = TimeZone.getDefault();
        try
        {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"));
            AgendaTime.ResolvedTime first = AgendaTime.resolve("2026-12-01T00:15", null, "Asia/Tokyo", 30);
            AgendaTime.DayBoundaries firstDay = AgendaTime.dayBoundaries("2026-12-01", "Asia/Tokyo");

            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
            AgendaTime.ResolvedTime second = AgendaTime.resolve("2026-12-01T00:15", null, "Asia/Tokyo", 30);
            AgendaTime.DayBoundaries secondDay = AgendaTime.dayBoundaries("2026-12-01", "Asia/Tokyo");

            assertEquals(first, second);
            assertEquals(firstDay, secondDay);
            assertEquals(Instant.parse("2026-11-30T15:15:00Z"), first.startsAt());
            assertEquals(LocalDate.parse("2026-12-01"), first.startsAt().atZone(ZoneId.of("Asia/Tokyo")).toLocalDate());
        } finally
        {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void invalidInputMessagesDoNotExposeSubmittedValuesOrParserCauses()
    {
        IllegalArgumentException localFailure = assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("FictionalTimeCanary", null, "UTC", 30));
        IllegalArgumentException zoneFailure = assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.requireTimeZone("FictionalZoneCanary"));
        IllegalArgumentException offsetFailure = assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.resolve("2026-12-01T09:15", "FictionalOffsetCanary", "UTC", 30));
        IllegalArgumentException dateFailure = assertThrows(IllegalArgumentException.class,
                () -> AgendaTime.dayBoundaries("FictionalDateCanary", "UTC"));

        for (IllegalArgumentException failure : List.of(localFailure, zoneFailure, offsetFailure, dateFailure))
        {
            assertFalse(failure.getMessage().contains("Canary"));
            assertNull(failure.getCause());
        }
    }

    @Test
    void containsOnlySixApprovedAppointmentStatuses()
    {
        assertEquals(List.of(AppointmentStatus.SCHEDULED, AppointmentStatus.ARRIVED, AppointmentStatus.IN_PROGRESS,
                AppointmentStatus.COMPLETED, AppointmentStatus.NO_SHOW, AppointmentStatus.CANCELLED),
                List.of(AppointmentStatus.values()));
    }
}

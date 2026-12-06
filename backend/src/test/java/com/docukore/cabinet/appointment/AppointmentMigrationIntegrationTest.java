package com.docukore.cabinet.appointment;

import com.docukore.support.SharedPostgresTest;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tenant V15 persistence contract against the existing PostgreSQL service and invocation-owned schemas. */
class AppointmentMigrationIntegrationTest extends SharedPostgresTest
{
    /** All supported scheduling states, including historical states that continue to reserve their interval. */
    private static final List<String> STATUSES = List.of(
        "SCHEDULED", "ARRIVED", "IN_PROGRESS", "COMPLETED", "NO_SHOW", "CANCELLED");
    /** Exact runtime table privilege matrix includes privileges which broad default grants must not leak. */
    private static final List<String> TABLE_PRIVILEGES = List.of(
        "SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER", "MAINTAIN");
    /** Initialization is the only mutable portion of the seeded settings row. */
    private static final Set<String> SETTINGS_UPDATES = Set.of("time_zone", "initialized_by", "initialized_at");
    /** Patient association and creation provenance remain immutable to the runtime identity. */
    private static final Set<String> APPOINTMENT_UPDATES = Set.of(
        "starts_at", "ends_at", "duration_minutes", "status", "reason", "notes", "cancellation_reason", "version",
        "updated_at", "updated_by");
    /** History records field names only, never copies of free-text values. */
    private static final List<String> CHANGED_FIELDS = List.of(
        "starts_at", "ends_at", "duration_minutes", "status", "reason", "notes", "cancellation_reason");
    /** Deterministic finite start instant; no fixture depends on the machine timezone or current clock. */
    private static final OffsetDateTime START = OffsetDateTime.parse("2025-01-02T10:00:00Z");
    /** Synthetic actor identity; no cross-schema platform foreign key is required. */
    private static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-000000000015");

    @Override
    protected boolean migratePlatformAtStart()
    {
        return false;
    }

    @Test
    void freshSchemasValidateAndHaveIndependentHistoriesSettingsAndAppointments()
    {
        var extensions = jdbc.queryForList("SELECT extname FROM pg_catalog.pg_extension ORDER BY extname",
            String.class);
        String first = tenant("latest");
        String second = tenant("latest");
        List<String> versions = List.of(
            "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15", "16", "17");
        for (String schema : List.of(first, second))
        {
            assertEquals(versions, jdbc.queryForList("SELECT version FROM " + schema
                + ".flyway_schema_history_tenant WHERE success AND version IS NOT NULL ORDER BY installed_rank",
                String.class));
            assertEquals(23, jdbc.queryForObject("SELECT count(*) FROM information_schema.tables"
                + " WHERE table_schema = ? AND table_type = 'BASE TABLE'"
                + " AND table_name <> 'flyway_schema_history_tenant'", Integer.class, schema));
            assertDoesNotThrow(() -> tenantFlyway(schema, "latest").validate());
            assertEquals(0, tenantFlyway(schema, "latest").migrate().migrationsExecuted);
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + schema
                + ".agenda_settings WHERE id AND time_zone IS NULL"
                + " AND initialized_by IS NULL AND initialized_at IS NULL", Integer.class));
            assertSchemaContract(schema);
        }
        assertEquals(extensions,
            jdbc.queryForList("SELECT extname FROM pg_catalog.pg_extension ORDER BY extname", String.class));

        UUID patient = patient(first);
        UUID appointment = appointment(jdbc, first, patient, START, 30, "SCHEDULED");
        event(jdbc, first, appointment, 1, "CREATED");
        jdbc.update("UPDATE " + first + ".agenda_settings SET time_zone = 'Africa/Tunis',"
            + " initialized_by = ?, initialized_at = ? WHERE id", ACTOR, START);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + second + ".appointments", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + second + ".appointment_events", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + second
            + ".agenda_settings WHERE time_zone IS NULL", Integer.class));
        assertDatabaseError("23503", "appointments_patient_fk",
            () -> appointment(jdbc, second, patient, START, 30, "SCHEDULED"));
        assertDatabaseError("23503", "appointment_events_appointment_fk",
            () -> event(jdbc, second, appointment, 1, "CREATED"));
    }

    @Test
    void v14ToV15UpgradePreservesEveryOriginalHistoryRowChecksumAndExistingTableRow()
    {
        String schema = tenant("14");
        UUID patient = patient(schema);
        jdbc.update("UPDATE " + schema + ".patients SET initial_note = 'Fictional preserved note' WHERE id = ?",
            patient);
        jdbc.update("INSERT INTO " + schema + ".patient_contacts"
            + " (id, patient_id, contact_type, value, value_normalized, is_current, created_at)"
            + " VALUES (?, ?, 'PHONE', 'Fictional original input', '+21620999888', true, ?)",
            UUID.randomUUID(), patient, START);
        jdbc.update("INSERT INTO " + schema + ".consultations"
            + " (id, patient_id, consultation_date, note, created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional preserved consultation', ?, ?)",
            UUID.randomUUID(), patient, START, START, START);
        jdbc.update("INSERT INTO " + schema + ".patient_conditions"
            + " (id, patient_id, condition_name, note, created_at, updated_at, created_by)"
            + " VALUES (?, ?, 'Fictional condition', 'Fictional preserved condition note', ?, ?, ?)",
            UUID.randomUUID(), patient, START, START, ACTOR);
        jdbc.update("INSERT INTO " + schema + ".patient_allergies"
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, created_at, updated_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional allergen', 'UNKNOWN', ?, ?)",
            UUID.randomUUID(), patient, START, START);
        var history = jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant ORDER BY installed_rank");
        assertEquals(14, history.size());
        history.forEach(row -> assertNotNull(row.get("checksum")));
        Map<String, List<String>> originalRows = new LinkedHashMap<>();
        for (String table : jdbc.queryForList("SELECT table_name FROM information_schema.tables"
            + " WHERE table_schema = ? AND table_type = 'BASE TABLE'"
            + " AND table_name <> 'flyway_schema_history_tenant' ORDER BY table_name", String.class, schema))
        {
            originalRows.put(table, rows(schema, table));
        }
        assertEquals(19, originalRows.size());

        var appointmentMigration = tenantFlyway(schema, "15");
        assertEquals(1, appointmentMigration.migrate().migrationsExecuted);

        assertEquals(history, jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant WHERE version::integer <= 14 ORDER BY installed_rank"));
        assertEquals(15, jdbc.queryForObject("SELECT max(version::integer) FROM " + schema
            + ".flyway_schema_history_tenant WHERE success", Integer.class));
        originalRows.forEach((table, original) -> assertEquals(original, rows(schema, table), table));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".appointments", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".appointment_events", Integer.class));
        assertSchemaContract(schema);
        assertDoesNotThrow(appointmentMigration::validate);
        assertEquals(0, appointmentMigration.migrate().migrationsExecuted);
    }

    @Test
    void settingsRequireTheTrueSingletonAndAnAllNullOrAllPresentInitializationTriple()
    {
        String schema = tenant("latest");
        assertCheckViolation(() -> jdbc.update("UPDATE " + schema + ".agenda_settings SET id = false"));
        assertEquals("23505", databaseFailure(() -> jdbc.update(
            "INSERT INTO " + schema + ".agenda_settings (id) VALUES (true)")).getSQLState());
        for (String assignment : List.of(
            "time_zone = 'Africa/Tunis'",
            "initialized_by = '" + ACTOR + "'::uuid",
            "initialized_at = TIMESTAMPTZ '2025-01-02 10:00:00+00'",
            "time_zone = 'Africa/Tunis', initialized_by = '" + ACTOR + "'::uuid",
            "time_zone = 'Africa/Tunis', initialized_at = TIMESTAMPTZ '2025-01-02 10:00:00+00'",
            "initialized_by = '" + ACTOR + "'::uuid, initialized_at = TIMESTAMPTZ '2025-01-02 10:00:00+00'"))
        {
            assertCheckViolation(() -> jdbc.update("UPDATE " + schema + ".agenda_settings SET " + assignment));
        }
        assertEquals(1, jdbc.update("UPDATE " + schema + ".agenda_settings"
            + " SET time_zone = 'Africa/Tunis', initialized_by = ?, initialized_at = ?", ACTOR, START));
        for (String column : SETTINGS_UPDATES)
        {
            assertCheckViolation(() -> jdbc.update("UPDATE " + schema + ".agenda_settings SET " + column + " = NULL"));
        }
        assertEquals(1, jdbc.update("UPDATE " + schema + ".agenda_settings"
            + " SET time_zone = NULL, initialized_by = NULL, initialized_at = NULL"));
    }

    @Test
    void restrictiveForeignKeysProtectPatientsAndAppointmentHistory()
    {
        String schema = tenant("latest");
        UUID patient = patient(schema);
        UUID appointment = appointment(jdbc, schema, patient, START, 30, "CANCELLED");
        assertDatabaseError("23001", "appointments_patient_fk",
            () -> jdbc.update("DELETE FROM " + schema + ".patients WHERE id = ?", patient));
        event(jdbc, schema, appointment, 1, "CREATED");
        assertDatabaseError("23001", "appointment_events_appointment_fk",
            () -> jdbc.update("DELETE FROM " + schema + ".appointments WHERE id = ?", appointment));
        assertDatabaseError("23503", "appointments_patient_fk",
            () -> appointment(jdbc, schema, UUID.randomUUID(), START.plusHours(1), 30, "SCHEDULED"));
        assertDatabaseError("23503", "appointment_events_appointment_fk",
            () -> event(jdbc, schema, UUID.randomUUID(), 1, "CREATED"));
    }

    @Test
    void halfOpenRangesRejectAllOverlapShapesButPermitBothAdjacentBoundaries()
    {
        String schema = tenant("latest");
        UUID firstPatient = patient(schema);
        UUID secondPatient = patient(schema);
        appointment(jdbc, schema, firstPatient, START, 30, "SCHEDULED");
        for (int offset : List.of(-10, 0, 10, 25))
        {
            assertDatabaseError("23P01", "appointments_no_overlap",
                () -> appointment(jdbc, schema, secondPatient, START.plusMinutes(offset), 30, "SCHEDULED"));
        }
        assertDatabaseError("23P01", "appointments_no_overlap",
            () -> appointment(jdbc, schema, secondPatient, START.minusMinutes(30), 90, "SCHEDULED"));
        assertDatabaseError("23P01", "appointments_no_overlap",
            () -> appointment(jdbc, schema, secondPatient, START.plusMinutes(5), 5, "SCHEDULED"));
        appointment(jdbc, schema, secondPatient, START.minusMinutes(30), 30, "SCHEDULED");
        UUID adjacent = appointment(jdbc, schema, secondPatient, START.plusMinutes(30), 30, "SCHEDULED");
        assertDatabaseError("23P01", "appointments_no_overlap", () -> jdbc.update("UPDATE " + schema
            + ".appointments SET starts_at = ?, ends_at = ? WHERE id = ?",
            START.plusMinutes(25), START.plusMinutes(55), adjacent));
    }

    @Test
    void onlyCancelledRowsReleaseTheirRangeIncludingCompletedAndNoShowHistory()
    {
        String schema = tenant("latest");
        UUID patient = patient(schema);
        for (int index = 0; index < STATUSES.size(); index++)
        {
            String status = STATUSES.get(index);
            OffsetDateTime start = START.plusDays(index);
            UUID original = appointment(jdbc, schema, patient, start, 30, status);
            if ("CANCELLED".equals(status))
            {
                appointment(jdbc, schema, patient, start, 30, "SCHEDULED");
                assertDatabaseError("23P01", "appointments_no_overlap", () -> jdbc.update("UPDATE " + schema
                    + ".appointments SET status = 'SCHEDULED' WHERE id = ?", original));
            } else
            {
                assertDatabaseError("23P01", "appointments_no_overlap",
                    () -> appointment(jdbc, schema, patient, start, 30, "SCHEDULED"));
                appointment(jdbc, schema, patient, start, 30, "CANCELLED");
                jdbc.update("UPDATE " + schema + ".appointments SET status = 'CANCELLED' WHERE id = ?", original);
                appointment(jdbc, schema, patient, start, 30, "SCHEDULED");
            }
        }
    }

    @Test
    void durationIsFiveToTwoHundredFortyMinutesInFiveMinuteStepsAndMatchesElapsedTime()
    {
        String schema = tenant("latest");
        UUID patient = patient(schema);
        for (int duration : List.of(-5, 0, 1, 4, 6, 239, 241, 245))
        {
            assertDatabaseError("23514", "appointments_duration_valid",
                () -> appointment(jdbc, schema, patient, START, duration, "CANCELLED"));
        }
        UUID shortest = appointment(jdbc, schema, patient, START, 5, "CANCELLED");
        appointment(jdbc, schema, patient, START, 240, "CANCELLED");
        assertDatabaseError("23514", "appointments_interval_valid", () -> jdbc.update("UPDATE " + schema
            + ".appointments SET ends_at = starts_at + INTERVAL '6 minutes' WHERE id = ?", shortest));
        assertDatabaseError("23514", "appointments_interval_valid", () -> jdbc.update("UPDATE " + schema
            + ".appointments SET ends_at = starts_at WHERE id = ?", shortest));
        assertDatabaseError("23514", "appointments_interval_valid", () -> jdbc.update("UPDATE " + schema
            + ".appointments SET ends_at = starts_at - INTERVAL '5 minutes' WHERE id = ?", shortest));
        assertDatabaseError("23514", "appointments_interval_valid", () -> jdbc.update("UPDATE " + schema
            + ".appointments SET ends_at = starts_at + INTERVAL '5 minutes 1 second' WHERE id = ?", shortest));

        transactions.executeWithoutResult(status ->
        {
            jdbc.execute("SET LOCAL TIME ZONE 'Europe/Paris'");
            UUID crossingDst = appointment(jdbc, schema, patient,
                OffsetDateTime.parse("2025-03-30T01:30:00+01:00"), 120, "CANCELLED");
            assertEquals(7200L, jdbc.queryForObject("SELECT extract(epoch FROM ends_at - starts_at)::bigint FROM "
                + schema + ".appointments WHERE id = ?", Long.class, crossingDst));
        });
    }

    @Test
    void appointmentInstantsMustBeFiniteAndStatusesAndVersionsAreChecked()
    {
        String schema = tenant("latest");
        UUID appointment = appointment(jdbc, schema, patient(schema), START, 30, "CANCELLED");
        for (String column : List.of("starts_at", "ends_at", "created_at", "updated_at"))
        {
            for (String infinity : List.of("infinity", "-infinity"))
            {
                assertCheckViolation(() -> jdbc.update("UPDATE " + schema + ".appointments SET " + column
                    + " = ?::timestamptz WHERE id = ?", infinity, appointment));
            }
        }
        for (String invalid : List.of("", "CONFIRMED", "RESCHEDULED", "scheduled"))
        {
            assertDatabaseError("23514", "appointments_status_valid", () -> jdbc.update("UPDATE " + schema
                + ".appointments SET status = ? WHERE id = ?", invalid, appointment));
        }
        for (long invalid : List.of(0L, -1L))
        {
            assertDatabaseError("23514", "appointments_version_valid", () -> jdbc.update("UPDATE " + schema
                + ".appointments SET version = ? WHERE id = ?", invalid, appointment));
        }
        jdbc.update("UPDATE " + schema + ".appointments SET version = ? WHERE id = ?", Long.MAX_VALUE, appointment);
    }

    @Test
    void optionalTextHasExactBoundsAndRequiredAppointmentColumnsCannotBeCleared()
    {
        String schema = tenant("latest");
        UUID appointment = appointment(jdbc, schema, patient(schema), START, 30, "CANCELLED");
        for (var bound : Map.of("reason", 255, "notes", 2000, "cancellation_reason", 255).entrySet())
        {
            String update = "UPDATE " + schema + ".appointments SET " + bound.getKey() + " = ? WHERE id = ?";
            assertEquals(1, jdbc.update(update, "x".repeat(bound.getValue()), appointment));
            assertEquals("22001", databaseFailure(
                () -> jdbc.update(update, "x".repeat(bound.getValue() + 1), appointment)).getSQLState());
            assertEquals(1, jdbc.update(update, null, appointment));
        }
        assertRequiredColumns(schema, "appointments", appointment, List.of(
            "id", "patient_id", "starts_at", "ends_at", "duration_minutes", "status", "version", "created_at",
            "updated_at", "created_by", "updated_by"));
    }

    @Test
    void eventVersionsAreUniquePerAppointmentAndChangedFieldsContainOnlyAllowlistedNames()
    {
        String schema = tenant("latest");
        UUID patient = patient(schema);
        UUID first = appointment(jdbc, schema, patient, START, 30, "CANCELLED");
        UUID second = appointment(jdbc, schema, patient, START, 30, "CANCELLED");
        UUID created = event(jdbc, schema, first, 1, "CREATED");
        assertDatabaseError("23505", "appointment_events_version_unique",
            () -> event(jdbc, schema, first, 1, "CREATED"));
        event(jdbc, schema, second, 1, "CREATED");
        for (long invalid : List.of(0L, -1L))
        {
            assertCheckViolation(() -> jdbc.update("UPDATE " + schema
                + ".appointment_events SET version = ? WHERE id = ?", invalid, created));
        }
        for (String field : CHANGED_FIELDS)
        {
            assertEquals(1, jdbc.update("UPDATE " + schema
                + ".appointment_events SET changed_fields = ARRAY[?]::text[] WHERE id = ?", field, created));
        }
        assertEquals(1, jdbc.update("UPDATE " + schema + ".appointment_events SET changed_fields = ARRAY["
            + "'starts_at', 'ends_at', 'duration_minutes', 'status', 'reason', 'notes', 'cancellation_reason']::text[]"
            + " WHERE id = ?", created));
        assertEquals(1, jdbc.update("UPDATE " + schema
            + ".appointment_events SET changed_fields = ARRAY[]::text[] WHERE id = ?", created));
        for (String field : List.of("patient_id", "created_by", "Fictional note content", "", "STARTS_AT"))
        {
            assertDatabaseError("23514", "appointment_events_changed_fields_valid", () -> jdbc.update("UPDATE "
                + schema + ".appointment_events SET changed_fields = ARRAY['notes', ?]::text[] WHERE id = ?",
                field, created));
        }
    }

    @Test
    void eventKindsRequireTheMatchingPreviousSnapshotAndTrustedActorRoleAndFiniteOccurrence()
    {
        String schema = tenant("latest");
        UUID appointment = appointment(jdbc, schema, patient(schema), START, 30, "CANCELLED");
        UUID created = event(jdbc, schema, appointment, 1, "CREATED");
        for (String invalid : List.of("", "DELETED", "created"))
        {
            assertDatabaseError("23514", "appointment_events_kind_valid", () -> jdbc.update("UPDATE " + schema
                + ".appointment_events SET event_kind = ? WHERE id = ?", invalid, created));
        }
        assertCheckViolation(() -> jdbc.update("UPDATE " + schema + ".appointment_events"
            + " SET previous_starts_at = ?, previous_ends_at = ?, previous_status = 'SCHEDULED' WHERE id = ?",
            START, START.plusMinutes(30), created));
        for (int index = 0; index < List.of("EDITED", "RESCHEDULED", "STATUS_CHANGED").size(); index++)
        {
            String kind = List.of("EDITED", "RESCHEDULED", "STATUS_CHANGED").get(index);
            UUID changed = event(jdbc, schema, appointment, index + 2, kind);
            for (String column : List.of("previous_starts_at", "previous_ends_at", "previous_status"))
            {
                assertCheckViolation(() -> jdbc.update("UPDATE " + schema
                    + ".appointment_events SET " + column + " = NULL WHERE id = ?", changed));
            }
            assertCheckViolation(() -> jdbc.update("UPDATE " + schema + ".appointment_events"
                + " SET previous_starts_at = NULL, previous_ends_at = NULL, previous_status = NULL WHERE id = ?",
                changed));
        }
        for (String column : List.of("previous_starts_at", "previous_ends_at", "previous_status"))
        {
            String value = "previous_status".equals(column) ? "'SCHEDULED'" : "TIMESTAMPTZ '2025-01-02 10:00:00+00'";
            assertCheckViolation(() -> jdbc.update("UPDATE " + schema + ".appointment_events SET " + column
                + " = " + value + " WHERE id = ?", created));
        }
        for (String valid : List.of("OWNER", "MEMBER"))
        {
            assertEquals(1, jdbc.update("UPDATE " + schema
                + ".appointment_events SET actor_role = ? WHERE id = ?", valid, created));
        }
        for (String invalid : List.of("SECRETARY", "ADMIN", "owner", ""))
        {
            assertCheckViolation(() -> jdbc.update("UPDATE " + schema
                + ".appointment_events SET actor_role = ? WHERE id = ?", invalid, created));
        }
        for (String infinity : List.of("infinity", "-infinity"))
        {
            assertCheckViolation(() -> jdbc.update("UPDATE " + schema
                + ".appointment_events SET occurred_at = ?::timestamptz WHERE id = ?", infinity, created));
        }
        assertRequiredColumns(schema, "appointment_events", created, List.of(
            "id", "appointment_id", "version", "event_kind", "actor_id", "actor_role", "occurred_at",
            "new_starts_at", "new_ends_at", "new_status", "changed_fields"));
    }

    @Test
    void runtimeHasExactTableAndColumnGrantsAndCanAppendButCannotRewriteHistoryOrCreationProvenance()
    {
        String schema = tenant("latest");
        UUID patient = patient(schema);
        try (var runtimePool = TestFixtures.createRuntimeDataSource(schema))
        {
            JdbcTemplate runtime = new JdbcTemplate(runtimePool);
            assertEquals("docukore_app", runtime.queryForObject("SELECT current_user", String.class));
            assertRuntimePrivileges(runtime, schema, "agenda_settings", Set.of("SELECT"), SETTINGS_UPDATES);
            assertRuntimePrivileges(runtime, schema, "appointments", Set.of("SELECT", "INSERT"), APPOINTMENT_UPDATES);
            assertRuntimePrivileges(runtime, schema, "appointment_events", Set.of("SELECT", "INSERT"), Set.of());
            assertEquals(1, runtime.update("UPDATE " + schema + ".agenda_settings"
                + " SET time_zone = 'Africa/Tunis', initialized_by = ?, initialized_at = ? WHERE id", ACTOR, START));
            UUID appointment = appointment(runtime, schema, patient, START, 30, "SCHEDULED");
            assertEquals(1, runtime.update("UPDATE " + schema + ".appointments"
                + " SET starts_at = ?, ends_at = ?, duration_minutes = 60, status = 'CANCELLED',"
                + " reason = 'Fictional reason', notes = 'Fictional note',"
                + " cancellation_reason = 'Fictional cancellation',"
                + " version = 2, updated_at = ?, updated_by = ? WHERE id = ?",
                START.plusHours(1), START.plusHours(2), START.plusMinutes(1), UUID.randomUUID(), appointment));
            UUID event = event(runtime, schema, appointment, 2, "STATUS_CHANGED");
            assertEquals(1, runtime.queryForObject("SELECT count(*) FROM " + schema
                + ".appointments WHERE id = ? AND version = 2 AND status = 'CANCELLED'", Integer.class, appointment));
            assertEquals(1, runtime.queryForObject("SELECT count(*) FROM " + schema
                + ".appointment_events WHERE id = ?", Integer.class, event));
            for (String sql : List.of(
                "INSERT INTO " + schema + ".agenda_settings (id) VALUES (true)",
                "UPDATE " + schema + ".agenda_settings SET id = id WHERE false",
                "UPDATE " + schema + ".appointments SET id = id WHERE false",
                "UPDATE " + schema + ".appointments SET patient_id = patient_id WHERE false",
                "UPDATE " + schema + ".appointments SET created_at = created_at WHERE false",
                "UPDATE " + schema + ".appointments SET created_by = created_by WHERE false",
                "UPDATE " + schema + ".appointment_events SET event_kind = event_kind WHERE false",
                "SELECT * FROM " + schema + ".flyway_schema_history_tenant",
                "ALTER TABLE " + schema + ".appointments ADD COLUMN forbidden integer"))
            {
                assertEquals("42501", databaseFailure(() -> runtime.execute(sql)).getSQLState());
            }
            for (String table : List.of("agenda_settings", "appointments", "appointment_events"))
            {
                assertEquals("42501", databaseFailure(
                    () -> runtime.execute("DELETE FROM " + schema + "." + table + " WHERE false")).getSQLState());
                assertEquals("42501", databaseFailure(
                    () -> runtime.execute("TRUNCATE " + schema + "." + table)).getSQLState());
            }
        }
    }

    private void assertSchemaContract(String schema)
    {
        assertColumns(schema, "agenda_settings", Map.of(
            "id", "boolean!", "time_zone", "character varying(255)", "initialized_by", "uuid",
            "initialized_at", "timestamp with time zone"));
        assertColumns(schema, "appointments", Map.ofEntries(
            Map.entry("id", "uuid!"), Map.entry("patient_id", "uuid!"),
            Map.entry("starts_at", "timestamp with time zone!"), Map.entry("ends_at", "timestamp with time zone!"),
            Map.entry("duration_minutes", "integer!"), Map.entry("status", "character varying(32)!"),
            Map.entry("reason", "character varying(255)"), Map.entry("notes", "character varying(2000)"),
            Map.entry("cancellation_reason", "character varying(255)"), Map.entry("version", "bigint!"),
            Map.entry("created_at", "timestamp with time zone!"), Map.entry("updated_at", "timestamp with time zone!"),
            Map.entry("created_by", "uuid!"), Map.entry("updated_by", "uuid!")));
        assertColumns(schema, "appointment_events", Map.ofEntries(
            Map.entry("id", "uuid!"), Map.entry("appointment_id", "uuid!"), Map.entry("version", "bigint!"),
            Map.entry("event_kind", "character varying(32)!"), Map.entry("actor_id", "uuid!"),
            Map.entry("actor_role", "character varying(16)!"), Map.entry("occurred_at", "timestamp with time zone!"),
            Map.entry("previous_starts_at", "timestamp with time zone"),
            Map.entry("previous_ends_at", "timestamp with time zone"),
            Map.entry("previous_status", "character varying(32)"),
            Map.entry("new_starts_at", "timestamp with time zone!"),
            Map.entry("new_ends_at", "timestamp with time zone!"),
            Map.entry("new_status", "character varying(32)!"), Map.entry("changed_fields", "text[]!")));
        for (String table : List.of("agenda_settings", "appointments", "appointment_events"))
        {
            assertEquals(List.of("id"), jdbc.queryForList("SELECT a.attname FROM pg_catalog.pg_constraint c"
                + " JOIN pg_catalog.pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY(c.conkey)"
                + " WHERE c.conrelid = ?::regclass AND c.contype = 'p'", String.class, schema + "." + table));
        }
        for (String constraint : List.of("appointments_duration_valid", "appointments_interval_valid",
            "appointments_status_valid", "appointments_version_valid", "appointment_events_kind_valid",
            "appointment_events_changed_fields_valid"))
        {
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_constraint c"
                + " JOIN pg_catalog.pg_namespace n ON n.oid = c.connamespace"
                + " WHERE n.nspname = ? AND c.conname = ? AND c.contype = 'c' AND c.convalidated",
                Integer.class, schema, constraint));
        }
        assertRestrictiveForeignKey(schema, "appointments", "appointments_patient_fk", "patients");
        assertRestrictiveForeignKey(schema, "appointment_events", "appointment_events_appointment_fk", "appointments");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_constraint"
            + " WHERE conrelid = ?::regclass AND conname = 'appointment_events_version_unique'"
            + " AND contype = 'u' AND convalidated", Integer.class, schema + ".appointment_events"));
        String exclusion = jdbc.queryForObject("SELECT pg_catalog.pg_get_constraintdef(oid)"
            + " FROM pg_catalog.pg_constraint WHERE conrelid = ?::regclass"
            + " AND conname = 'appointments_no_overlap' AND contype = 'x' AND convalidated",
            String.class, schema + ".appointments");
        assertNotNull(exclusion);
        assertTrue(exclusion.contains("EXCLUDE USING gist"), exclusion);
        assertTrue(exclusion.contains("tstzrange(starts_at, ends_at, '[)'::text) WITH &&"), exclusion);
        assertTrue(exclusion.contains("status") && exclusion.contains("<>") && exclusion.contains("'CANCELLED'"),
            exclusion);
        assertBtreeIndex(schema, "appointments", "(starts_at, id)");
        assertBtreeIndex(schema, "appointments", "(patient_id)");
        assertBtreeIndex(schema, "appointment_events", "(appointment_id, version)");
    }

    private void assertColumns(String schema, String table, Map<String, String> expected)
    {
        Map<String, String> actual = new LinkedHashMap<>();
        jdbc.query("SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod)"
            + " || CASE WHEN a.attnotnull THEN '!' ELSE '' END AS specification FROM pg_catalog.pg_attribute a"
            + " WHERE a.attrelid = ?::regclass AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum",
            row ->
            {
                actual.put(row.getString("attname"), row.getString("specification"));
            }, schema + "." + table);
        assertEquals(expected, actual, table);
    }

    private void assertRestrictiveForeignKey(String schema, String table, String constraint, String target)
    {
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_constraint"
            + " WHERE conrelid = ?::regclass AND conname = ? AND contype = 'f'"
            + " AND confrelid = ?::regclass AND confdeltype = 'r' AND convalidated",
            Integer.class, schema + "." + table, constraint, schema + "." + target));
    }

    private void assertBtreeIndex(String schema, String table, String suffix)
    {
        List<String> definitions = jdbc.queryForList("SELECT indexdef FROM pg_catalog.pg_indexes"
            + " WHERE schemaname = ? AND tablename = ?", String.class, schema, table);
        assertTrue(definitions.stream().anyMatch(definition -> definition.endsWith(" USING btree " + suffix)),
            table + " index " + suffix);
    }

    private void assertRuntimePrivileges(JdbcTemplate runtime, String schema, String table,
        Set<String> tableGrants, Set<String> updateColumns)
    {
        String qualified = schema + "." + table;
        for (String privilege : TABLE_PRIVILEGES)
        {
            assertEquals(tableGrants.contains(privilege), runtime.queryForObject(
                "SELECT pg_catalog.has_table_privilege(current_user, ?, ?)", Boolean.class, qualified, privilege),
                table + " " + privilege);
            assertFalse(runtime.queryForObject("SELECT pg_catalog.has_table_privilege(current_user, ?, ?)",
                Boolean.class, qualified, privilege + " WITH GRANT OPTION"), table + " grant option " + privilege);
        }
        List<String> columns = jdbc.queryForList("SELECT column_name FROM information_schema.columns"
            + " WHERE table_schema = ? AND table_name = ? ORDER BY ordinal_position", String.class, schema, table);
        for (String privilege : List.of("SELECT", "INSERT", "UPDATE", "REFERENCES"))
        {
            for (String column : columns)
            {
                boolean allowed = tableGrants.contains(privilege)
                    || ("UPDATE".equals(privilege) && updateColumns.contains(column));
                assertEquals(allowed, runtime.queryForObject(
                    "SELECT pg_catalog.has_column_privilege(current_user, ?, ?, ?)",
                    Boolean.class, qualified, column, privilege), table + "." + column + " " + privilege);
                assertFalse(runtime.queryForObject("SELECT pg_catalog.has_column_privilege(current_user, ?, ?, ?)",
                    Boolean.class, qualified, column, privilege + " WITH GRANT OPTION"),
                    table + "." + column + " grant option " + privilege);
            }
        }
        assertFalse(jdbc.queryForObject("SELECT EXISTS ("
            + " SELECT 1 FROM pg_catalog.pg_class c CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) acl"
            + " WHERE c.oid = ?::regclass AND acl.grantee = 0 UNION ALL"
            + " SELECT 1 FROM pg_catalog.pg_attribute a CROSS JOIN LATERAL pg_catalog.aclexplode(a.attacl) acl"
            + " WHERE a.attrelid = ?::regclass AND acl.grantee = 0)", Boolean.class, qualified, qualified));
    }

    private void assertRequiredColumns(String schema, String table, UUID id, List<String> columns)
    {
        for (String column : columns)
        {
            var failure = databaseFailure(() -> jdbc.update(
                "UPDATE " + schema + "." + table + " SET " + column + " = NULL WHERE id = ?", id));
            assertEquals("23502", failure.getSQLState(), column);
            assertEquals(column, failure.getServerErrorMessage().getColumn());
        }
    }

    private void assertCheckViolation(org.junit.jupiter.api.function.Executable action)
    {
        assertEquals("23514", databaseFailure(action).getSQLState());
    }

    private List<String> rows(String schema, String table)
    {
        return jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + "." + table
            + " t ORDER BY to_jsonb(t)::text", String.class);
    }

    private UUID patient(String schema)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patients"
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional', 'Patient', ?, ?)", id, UUID.randomUUID(), id.toString(), START, START);
        return id;
    }

    private UUID appointment(JdbcTemplate target, String schema, UUID patient, OffsetDateTime start,
        int duration, String status)
    {
        UUID id = UUID.randomUUID();
        target.update("INSERT INTO " + schema + ".appointments"
            + " (id, patient_id, starts_at, ends_at, duration_minutes, status, version, created_at, updated_at,"
            + " created_by, updated_by) VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?)",
            id, patient, start, start.plusMinutes(duration), duration, status, START, START, ACTOR, ACTOR);
        return id;
    }

    private UUID event(JdbcTemplate target, String schema, UUID appointment, long version, String kind)
    {
        UUID id = UUID.randomUUID();
        boolean created = "CREATED".equals(kind);
        target.update("INSERT INTO " + schema + ".appointment_events"
            + " (id, appointment_id, version, event_kind, actor_id, actor_role, occurred_at,"
            + " previous_starts_at, previous_ends_at, previous_status, new_starts_at, new_ends_at, new_status,"
            + " changed_fields) VALUES (?, ?, ?, ?, ?, 'OWNER', ?, ?, ?, ?, ?, ?, 'SCHEDULED', ARRAY[]::text[])",
            id, appointment, version, kind, ACTOR, START, created ? null : START,
            created ? null : START.plusMinutes(30), created ? null : "SCHEDULED", START, START.plusMinutes(30));
        return id;
    }
}

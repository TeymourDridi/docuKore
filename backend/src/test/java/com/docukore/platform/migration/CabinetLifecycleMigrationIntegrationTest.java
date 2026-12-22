package com.docukore.platform.migration;

import com.docukore.platform.cabinet.CabinetPlatformMigrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CabinetLifecycleMigrationIntegrationTest extends CabinetPlatformMigrationTest
{

    @ParameterizedTest
    @ValueSource(strings = {"public", "portable"})
    void freshPlatformHasSixMigrationsWithoutAllocatingCabinets(String kind)
    {
        String schema = platform(kind, "latest");
        assertSixVersions(schema);
        requireSequence(schema);
        requireTable(schema, "cabinet_schema_allocations");
        requireTable(schema, "cabinet_schema_creation_receipts");
        requireTable(schema, "cabinet_legacy_schema_observations");
        requireTable(schema, "initial_cabinet_registrations");
        requireTable(schema, "email_verification_tokens");
        requireTable(schema, "cabinet_subscriptions");
        assertEquals(0, count(schema, "cabinets"));
        assertEquals(0, count(schema, "cabinet_schema_allocations"));
        assertEquals(0, count(schema, "cabinet_schema_creation_receipts"));
        assertEquals(0, count(schema, "cabinet_subscriptions"));
        assertEquals(Map.of("last_value", 0L, "is_called", false),
            jdbc.queryForMap("SELECT last_value, is_called FROM " + schema + ".cabinet_schema_number_seq"));
        platformFlyway(schema, "latest").validate();
    }

    @ParameterizedTest
    @ValueSource(strings = {"public", "portable"})
    void cabinetWithoutSequentialReservationIsRejected(String kind)
    {
        String schema = platform(kind, "latest");
        UUID owner = localUser(schema, "owner");
        UUID cabinet = UUID.fromString("00000000-0000-0000-0000-000000000001");
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
            INSERT INTO %s.cabinets (id, owner_id, name, schema_name,
                provisioning_status, created_at, provisioned_at)
            VALUES (?, ?, 'Fictional cabinet', ?, 'ACTIVE', now(), now())
            """.formatted(schema), cabinet, owner, legacyName(cabinet)));
        assertEquals(0, count(schema, "cabinets"));
        assertEquals(0, count(schema, "cabinet_schema_allocations"));
    }

    @Test
    void legacyReservationCannotBeForged()
    {
        String schema = platform("portable", "latest");
        requireTable(schema, "cabinet_schema_allocations");
        UUID cabinet = UUID.randomUUID();
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "INSERT INTO " + schema + ".cabinet_schema_allocations "
                + "(reservation_id, cabinet_id, allocation_kind, schema_name, allocated_at) "
                + "VALUES (?, ?, 'LEGACY', ?, CURRENT_TIMESTAMP)",
            UUID.randomUUID(), cabinet, legacyName(cabinet)));
        assertEquals(0, count(schema, "cabinet_schema_allocations"));
    }

    @Test
    void permanentCabinetMappingCannotBeChangedButDisplayNameCan()
    {
        String schema = platform("portable", "latest");
        UUID cabinet = reserveCabinet(schema, localUser(schema, "owner"));
        assertThrows(DataAccessException.class,
            () -> jdbc.update("UPDATE " + schema + ".cabinets SET schema_name = 'cabinet99999' WHERE id = ?", cabinet));
        assertThrows(DataAccessException.class, () -> jdbc.update(
            "UPDATE " + schema + ".cabinets SET id = ? WHERE id = ?", UUID.randomUUID(), cabinet));
        jdbc.update("UPDATE " + schema + ".cabinets SET name = 'Fictional renamed cabinet' WHERE id = ?", cabinet);
        assertEquals("cabinet00000", jdbc.queryForObject(
            "SELECT schema_name FROM " + schema + ".cabinets WHERE id = ?", String.class, cabinet));
        assertEquals("Fictional renamed cabinet", jdbc.queryForObject(
            "SELECT name FROM " + schema + ".cabinets WHERE id = ?", String.class, cabinet));
    }

    @Test
    void permanentAllocationAndLegacyObservationEvidenceRejectMutation()
    {
        String schema = platform("portable", "latest");
        UUID cabinet = reserveCabinet(schema, localUser(schema, "owner"));
        Map<String, Object> allocation = jdbc.queryForMap(
            "SELECT * FROM " + schema + ".cabinet_schema_allocations WHERE cabinet_id = ?", cabinet);
        UUID reservation = (UUID) allocation.get("reservation_id");
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "UPDATE " + schema + ".cabinet_schema_allocations SET schema_name = 'cabinet99999' WHERE cabinet_id = ?",
            cabinet));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "DELETE FROM " + schema + ".cabinet_schema_allocations WHERE cabinet_id = ?", cabinet));
        assertThrows(DataIntegrityViolationException.class,
            () -> jdbc.execute("TRUNCATE " + schema + ".cabinet_schema_allocations CASCADE"));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "INSERT INTO " + schema + ".cabinet_legacy_schema_observations "
                + "(cabinet_id, reservation_id, schema_name, namespace_oid, owner_oid) "
                + "VALUES (?, ?, 'cabinet00000', 1, 1)", cabinet, reservation));
        assertThrows(DataIntegrityViolationException.class,
            () -> jdbc.update("DELETE FROM " + schema + ".cabinet_legacy_schema_observations"));
        assertThrows(DataIntegrityViolationException.class,
            () -> jdbc.execute("TRUNCATE " + schema + ".cabinet_legacy_schema_observations"));
        assertEquals(0, count(schema, "cabinet_legacy_schema_observations"));
        assertEquals(allocation, jdbc.queryForMap(
            "SELECT * FROM " + schema + ".cabinet_schema_allocations WHERE cabinet_id = ?", cabinet));
        jdbc.update("DELETE FROM " + schema + ".cabinets WHERE id = ?", cabinet);
        assertEquals(0, count(schema, "cabinets"));
        assertEquals(allocation, jdbc.queryForMap(
            "SELECT * FROM " + schema + ".cabinet_schema_allocations WHERE cabinet_id = ?", cabinet));
    }

    @Test
    void trialMetadataRequiresExactly720ElapsedHoursAndOnlyOneInitialTrial()
    {
        String schema = platform("public", "latest");
        requireTable(schema, "cabinet_subscriptions");
        UUID owner = localUser(schema, "owner");
        UUID cabinet = reserveCabinet(schema, owner);
        Instant start = Instant.parse("2026-03-28T12:00:00Z");
        Instant end = Instant.parse("2026-04-27T12:00:00Z");
        insertTrial(schema, cabinet, start, end);
        assertEquals(2592000L, jdbc.queryForObject(
            "SELECT extract(epoch FROM (trial_ends_at - trial_started_at))::bigint FROM "
                + schema + ".cabinet_subscriptions WHERE cabinet_id = ?",
            Long.class, cabinet));
        assertThrows(org.springframework.dao.DuplicateKeyException.class,
            () -> insertTrial(schema, cabinet, start, end));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "UPDATE " + schema + ".cabinet_subscriptions SET trial_ends_at = trial_started_at WHERE cabinet_id = ?",
            cabinet));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "UPDATE " + schema + ".cabinet_subscriptions SET trial_ends_at = NULL WHERE cabinet_id = ?", cabinet));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "UPDATE " + schema + ".cabinet_subscriptions SET trial_ends_at = "
                + "trial_ends_at + interval '1 hour' WHERE cabinet_id = ?", cabinet));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
            "UPDATE " + schema + ".cabinet_subscriptions SET trial_started_at = trial_started_at + interval '1 day', "
                + "trial_ends_at = trial_ends_at + interval '1 day' WHERE cabinet_id = ?", cabinet));
        jdbc.update("UPDATE " + schema + ".cabinets SET administrative_status = 'SUSPENDED' WHERE id = ?", cabinet);
        assertEquals("TRIAL", jdbc.queryForObject(
            "SELECT subscription_status FROM " + schema + ".cabinet_subscriptions WHERE cabinet_id = ?",
            String.class, cabinet));
        assertEquals("cabinet00000", jdbc.queryForObject(
            "SELECT schema_name FROM " + schema + ".cabinets WHERE id = ?", String.class, cabinet));
        jdbc.update("UPDATE " + schema + ".cabinets SET administrative_status = 'AVAILABLE', "
            + "provisioning_attempt_id = ? WHERE id = ?", UUID.randomUUID(), cabinet);
        assertEquals(1, count(schema, "cabinet_subscriptions"));
    }

    private UUID reserveCabinet(String schema, UUID owner)
    {
        UUID cabinet = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".cabinet_schema_allocations "
            + "(reservation_id, cabinet_id, allocation_kind, schema_number, schema_name, allocated_at) "
            + "VALUES (?, ?, 'SEQUENTIAL', 0, 'cabinet00000', CURRENT_TIMESTAMP)", UUID.randomUUID(), cabinet);
        jdbc.update("INSERT INTO " + schema + ".cabinets (id, owner_id, name, schema_name, created_at) "
            + "VALUES (?, ?, 'Fictional cabinet', 'cabinet00000', CURRENT_TIMESTAMP)", cabinet, owner);
        return cabinet;
    }

    private void insertTrial(String schema, UUID cabinet, Instant start, Instant end)
    {
        jdbc.update("INSERT INTO " + schema + ".cabinet_subscriptions "
            + "(id, cabinet_id, subscription_status, trial_started_at, trial_ends_at) VALUES (?, ?, 'TRIAL', ?, ?)",
            UUID.randomUUID(), cabinet, java.sql.Timestamp.from(start), java.sql.Timestamp.from(end));
    }
}

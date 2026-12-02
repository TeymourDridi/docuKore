package com.docukore.platform.migration;

import com.docukore.cabinet.access.PermissionManagementReadiness;
import com.docukore.platform.PlatformProperties;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedPostgresTest;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Actual PostgreSQL ACL, ownership and runtime-write checks against invocation-owned migrated schemas. */
class RuntimeDatabasePrivilegesIntegrationTest extends SharedPostgresTest
{
    /** Explicit ordinary table privileges, including privileges runtime must never receive. */
    private static final List<String> TABLE_PRIVILEGES = List.of(
        "SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER", "MAINTAIN");
    /** General future table/session DML, not ownership or DDL privileges. */
    private static final List<String> DML = List.of("SELECT", "INSERT", "UPDATE", "DELETE");
    /** Save/find persistence and mutable registration state. */
    private static final List<String> READ_INSERT_UPDATE = List.of("SELECT", "INSERT", "UPDATE");

    @Test
    void restrictedLoginsRetainMigratorOwnershipAndRuntimeCannotPerformDdl() throws SQLException
    {
        String tenantSchema = tenant("latest");
        try (Connection migrator = OwnedTestDatabase.connection();
             Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertRole(migrator, "docukore_test_runner");
            assertRole(runtime, "docukore_app");
            assertEquals(0L, queryLong(runtime, "SELECT count(*) FROM pg_catalog.pg_auth_members "
                + "WHERE member = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user)"));
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.pg_has_role(current_user, 'docukore_test_runner', 'MEMBER')"));
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_database_privilege(current_user, current_database(), 'CREATE')"));
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_schema_privilege(current_user, 'public', 'CREATE')"));
            for (String schema : List.of(platformSchema, tenantSchema))
            {
                assertSchemaPrivileges(runtime, schema);
                assertMigratorOwnership(schema);
            }
            runtime.setAutoCommit(false);
            try
            {
                deny(runtime, "SET ROLE docukore_test_runner");
                deny(runtime, "CREATE SCHEMA runtime_denied_" + UUID.randomUUID().toString().replace("-", ""));
                deny(runtime, "CREATE TABLE " + table(platformSchema, "runtime_denied_table") + " (id integer)");
                deny(runtime, "CREATE SEQUENCE " + table(tenantSchema, "runtime_denied_sequence"));
                deny(runtime, "ALTER TABLE " + table(platformSchema, "users") + " ADD COLUMN denied integer");
                deny(runtime, "DROP TABLE " + table(tenantSchema, "audit_logs"));
                deny(runtime, "ALTER SCHEMA " + OwnedTestDatabase.identifier(tenantSchema)
                    + " RENAME TO runtime_denied_rename");
                deny(runtime, "ALTER SEQUENCE " + table(platformSchema, "cabinet_schema_number_seq")
                    + " RESTART WITH 0");
            } finally
            {
                runtime.rollback();
            }
        }
    }

    @Test
    void platformMinimumGrantsSupportRegistrationAllocationAndFullSessionDml() throws SQLException
    {
        Map<String, List<String>> grants = Map.ofEntries(
            Map.entry("users", READ_INSERT_UPDATE),
            Map.entry("installation_setup", List.of("SELECT", "UPDATE")),
            Map.entry("initial_cabinet_registrations", READ_INSERT_UPDATE),
            Map.entry("email_verification_tokens", READ_INSERT_UPDATE),
            Map.entry("cabinets", List.of("SELECT", "INSERT")),
            Map.entry("cabinet_schema_allocations", List.of("SELECT", "INSERT")),
            Map.entry("cabinet_memberships", List.of("SELECT")),
            Map.entry("membership_permissions", List.of("SELECT")),
            Map.entry("cabinet_subscriptions", List.of("SELECT")),
            Map.entry("cabinet_legacy_schema_observations", List.of("SELECT")),
            Map.entry("cabinet_schema_creation_receipts", List.of("SELECT")),
            Map.entry("spring_session", DML),
            Map.entry("spring_session_attributes", DML));
        try (Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertTableMatrix(runtime, platformSchema, grants);
            assertSequencePrivileges(runtime, platformSchema);
            assertEquals(14L, jdbc.queryForObject("SELECT max(version::integer) FROM "
                + table(platformSchema, "flyway_schema_history") + " WHERE success", Long.class));
            runtime.setAutoCommit(false);
            try
            {
                exerciseRuntimeRegistration(runtime);
                exerciseSessionDml(runtime);
                deny(runtime, "UPDATE " + table(platformSchema, "cabinet_schema_allocations")
                    + " SET allocated_at = CURRENT_TIMESTAMP WHERE false");
                deny(runtime, "INSERT INTO " + table(platformSchema, "cabinet_schema_creation_receipts")
                    + " SELECT * FROM " + table(platformSchema, "cabinet_schema_creation_receipts") + " WHERE false");
                deny(runtime, "DELETE FROM " + table(platformSchema, "cabinet_schema_creation_receipts")
                    + " WHERE false");
                deny(runtime, "TRUNCATE " + table(platformSchema, "cabinet_schema_allocations"));
                assertHistoryDenied(runtime, platformSchema, "flyway_schema_history");
            } finally
            {
                runtime.rollback();
            }
        }
    }

    @Test
    void tenantUpgradeNarrowsEarlierAuditGrantsAndSupportsPatientWritesWithoutAuditMutation() throws SQLException
    {
        String schema = tenant("7");
        jdbc.execute("GRANT UPDATE, DELETE, TRUNCATE ON " + table(schema, "audit_logs") + " TO docukore_app");
        tenantFlyway(schema, "13").migrate();
        assertEquals(13L, jdbc.queryForObject("SELECT max(version::integer) FROM "
            + table(schema, "flyway_schema_history_tenant") + " WHERE success", Long.class));
        try (Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertTableMatrix(runtime, schema, Map.of(
                "patients", READ_INSERT_UPDATE,
                "patient_contacts", List.of("SELECT", "INSERT"),
                "audit_logs", List.of("SELECT", "INSERT"),
                "consultations", List.of("SELECT", "INSERT"),
                "patient_allergies", List.of("SELECT", "INSERT"),
                "patient_conditions", List.of("SELECT", "INSERT")));
            assertEditableColumns(runtime, schema, "patient_allergies", List.of(
                "allergen_type", "allergen_name", "reaction_severity", "reaction_description", "onset_date",
                "is_active", "notes", "updated_at"));
            assertEditableColumns(runtime, schema, "patient_conditions",
                List.of("condition_name", "note", "is_active", "updated_at"));
            String contacts = table(schema, "patient_contacts");
            List<String> columns = jdbc.queryForList("SELECT column_name FROM information_schema.columns"
                + " WHERE table_schema = ? AND table_name = 'patient_contacts'", String.class, schema);
            for (String column : columns)
            {
                assertEquals("is_current".equals(column), queryBoolean(runtime,
                    "SELECT pg_catalog.has_column_privilege(current_user, ?, ?, 'UPDATE')", contacts, column), column);
            }
            assertSchemaPrivileges(runtime, schema);
            runtime.setAutoCommit(false);
            try
            {
                UUID patient = UUID.randomUUID();
                UUID cabinet = UUID.randomUUID();
                UUID actor = UUID.randomUUID();
                UUID event = UUID.randomUUID();
                assertEquals(1, update(runtime, "INSERT INTO " + table(schema, "patients")
                    + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
                    + " VALUES (?, ?, 'GRANT-PROBE', 'Fictional', 'GrantProbe', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                    patient, cabinet));
                UUID contact = UUID.randomUUID();
                assertEquals(1, update(runtime, "INSERT INTO " + contacts
                    + " (id, patient_id, contact_type, value, value_normalized, is_current, created_at)"
                    + " VALUES (?, ?, 'PHONE', 'Fictional original phone', '+21620999888', true, CURRENT_TIMESTAMP)",
                    contact, patient));
                assertEquals(1, update(runtime, "UPDATE " + contacts
                    + " SET is_current = false WHERE id = ?", contact));
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + contacts
                    + " WHERE id = ? AND is_current = false AND value_normalized = '+21620999888'", contact));
                deny(runtime, "UPDATE " + contacts + " SET value = 'Fictional forbidden overwrite' WHERE false");
                deny(runtime, "UPDATE " + contacts + " SET value_normalized = '+21620999777' WHERE false");
                deny(runtime, "DELETE FROM " + contacts + " WHERE false");
                assertEquals(1, update(runtime, "UPDATE " + table(schema, "patients")
                    + " SET archived_at = CURRENT_TIMESTAMP WHERE id = ?", patient));
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + table(schema, "patients")
                    + " WHERE id = ? AND archived_at IS NOT NULL", patient));
                assertEquals(1, update(runtime, "INSERT INTO " + table(schema, "audit_logs")
                    + " (id, cabinet_id, entity_type, entity_id, operation, user_id, timestamp)"
                    + " VALUES (?, ?, 'patient', ?, 'UPDATE', ?, CURRENT_TIMESTAMP)", event, cabinet, patient, actor));
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + table(schema, "audit_logs")
                    + " WHERE id = ?", event));
                deny(runtime, "UPDATE " + table(schema, "audit_logs") + " SET operation = 'DELETE'");
                deny(runtime, "DELETE FROM " + table(schema, "audit_logs"));
                deny(runtime, "TRUNCATE " + table(schema, "audit_logs"));
                deny(runtime, "DELETE FROM " + table(schema, "patients") + " WHERE false");
                assertHistoryDenied(runtime, schema, "flyway_schema_history_tenant");
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + table(schema, "audit_logs")
                    + " WHERE id = ? AND operation = 'UPDATE'", event));
            } finally
            {
                runtime.rollback();
            }
        }
    }

    @Test
    void v13RuntimeCanInsertReadAndEditOnlyAllowedConsultationColumns() throws SQLException
    {
        String schema = tenant("13");
        UUID patient = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(schema, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, 'GRANT-PROBE', 'Fictional', 'GrantProbe', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            patient, UUID.randomUUID());
        String consultations = table(schema, "consultations");
        try (Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_table_privilege(current_user, ?, 'UPDATE')", consultations));
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_any_column_privilege(current_user, ?, 'REFERENCES')", consultations));
            List<String> editable = List.of("consultation_date", "note", "updated_at");
            List<String> columns = jdbc.queryForList("SELECT column_name FROM information_schema.columns"
                + " WHERE table_schema = ? AND table_name = 'consultations'", String.class, schema);
            for (String column : columns)
            {
                assertEquals(editable.contains(column), queryBoolean(runtime,
                    "SELECT pg_catalog.has_column_privilege(current_user, ?, ?, 'UPDATE')", consultations, column),
                    column);
            }
            runtime.setAutoCommit(false);
            try
            {
                UUID id = UUID.randomUUID();
                assertEquals(1, update(runtime, "INSERT INTO " + consultations
                    + " (id, patient_id, consultation_date, note, created_at, updated_at) VALUES (?, ?,"
                    + " TIMESTAMPTZ '2025-01-02 09:00:00+00', 'Fictional note',"
                    + " TIMESTAMPTZ '2025-01-02 10:00:00+00', TIMESTAMPTZ '2025-01-02 10:00:00+00')", id, patient));
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + consultations
                    + " WHERE id = ? AND patient_id = ? AND note = 'Fictional note'", id, patient));
                assertEquals(1, update(runtime, "UPDATE " + consultations
                    + " SET consultation_date = TIMESTAMPTZ '2025-01-02 09:30:00+00', note = 'Fictional edited note',"
                    + " updated_at = TIMESTAMPTZ '2025-01-02 10:30:00+00' WHERE id = ? AND patient_id = ?",
                    id, patient));
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + consultations
                    + " WHERE id = ? AND patient_id = ? AND note = 'Fictional edited note'"
                    + " AND consultation_date = TIMESTAMPTZ '2025-01-02 09:30:00+00'"
                    + " AND created_at = TIMESTAMPTZ '2025-01-02 10:00:00+00'"
                    + " AND updated_at = TIMESTAMPTZ '2025-01-02 10:30:00+00'", id, patient));
                for (String column : List.of("id", "patient_id", "created_at"))
                {
                    deny(runtime, "UPDATE " + consultations + " SET " + column + " = " + column);
                }
                deny(runtime, "DELETE FROM " + consultations);
                deny(runtime, "TRUNCATE " + consultations);
            } finally
            {
                runtime.rollback();
            }
        }
    }

    @Test
    void platformDeletionPermissionViewOnlyGrantsAndRevokesItsFixedCode() throws SQLException
    {
        String schema = newPlatform("12");
        UUID owner = TestFixtures.createUser(jdbc, schema);
        UUID member = TestFixtures.createUser(jdbc, schema);
        UUID cabinet = TestFixtures.createCabinet(jdbc, schema, owner, null).cabinetId();
        TestFixtures.createMembership(jdbc, schema, cabinet, member, "MEMBER", "SECRETARY");
        UUID membership = jdbc.queryForObject("SELECT id FROM " + table(schema, "cabinet_memberships")
            + " WHERE cabinet_id = ? AND user_id = ?", UUID.class, cabinet, member);
        String permissions = table(schema, "membership_permissions");
        UUID readWrite = UUID.randomUUID();
        jdbc.update("INSERT INTO " + permissions + " (id, membership_id, permission_code, granted_at, granted_by)"
            + " VALUES (?, ?, 'READ_WRITE', CURRENT_TIMESTAMP, ?)", readWrite, membership, owner);
        String readGrants = "SELECT * FROM " + permissions + " ORDER BY id";
        String migrationHistory = table(schema, "flyway_schema_history");
        var grants = jdbc.queryForList(readGrants);
        var applied = jdbc.queryForList("SELECT * FROM " + migrationHistory + " ORDER BY installed_rank");

        assertEquals(1, platformFlyway(schema, "13").migrate().migrationsExecuted);
        assertEquals(grants, jdbc.queryForList(readGrants));
        assertEquals(applied, jdbc.queryForList("SELECT * FROM " + migrationHistory
            + " WHERE version::integer <= 12 ORDER BY installed_rank"));

        String name = "record_deletion_permissions";
        String view = table(schema, name);
        try (Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertNoTablePrivileges(runtime, view);
            assertColumnPrivileges(runtime, schema, name, "SELECT", List.of("membership_id", "revoked_at"));
            assertColumnPrivileges(runtime, schema, name, "INSERT",
                List.of("id", "membership_id", "permission_code", "granted_at", "granted_by"));
            assertEditableColumns(runtime, schema, name, List.of("revoked_at"));
            runtime.setAutoCommit(false);
            try
            {
                String insert = "INSERT INTO " + view + " (id, membership_id, permission_code, granted_at, granted_by)"
                    + " VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?) ON CONFLICT DO NOTHING";
                UUID first = UUID.randomUUID();
                assertEquals(1, update(runtime, insert, first, membership, "DELETE_RECORDS", owner));
                assertEquals(0, update(runtime, insert, UUID.randomUUID(), membership, "DELETE_RECORDS", owner));
                assertEquals(0L, queryLong(runtime, "SELECT count(*) FROM " + view
                    + " WHERE membership_id = ? AND revoked_at IS NOT NULL", membership));

                String revoke = "UPDATE " + view + " SET revoked_at = CURRENT_TIMESTAMP"
                    + " WHERE membership_id = ? AND revoked_at IS NULL";
                assertEquals(1, update(runtime, revoke, membership));
                assertEquals(0, update(runtime, revoke, membership));
                assertEquals(1, update(runtime, insert, UUID.randomUUID(), membership, "DELETE_RECORDS", owner));
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + permissions
                    + " WHERE id = ? AND revoked_at IS NOT NULL AND granted_by = ?", first, owner));
                assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + permissions
                    + " WHERE id = ? AND revoked_at IS NULL", readWrite));

                deny(runtime, "44000", insert, UUID.randomUUID(), membership, "READ_ONLY", owner);
                deny(runtime, "UPDATE " + view + " SET permission_code = 'READ_WRITE' WHERE false");
                deny(runtime, "DELETE FROM " + view + " WHERE false");
                deny(runtime, "INSERT INTO " + permissions + " SELECT * FROM " + permissions + " WHERE false");
                deny(runtime, "UPDATE " + permissions + " SET revoked_at = CURRENT_TIMESTAMP WHERE false");
                deny(runtime, "DELETE FROM " + permissions + " WHERE false");
                deny(runtime, "TRUNCATE " + permissions);
            } finally
            {
                runtime.rollback();
            }
        }
    }

    @Test
    void v14AddsIndependentWriteGrantViewWithoutRewritingExistingPermissionsOrHistory() throws SQLException
    {
        String schema = newPlatform("13");
        String tenantSchema = tenant("14");
        String permissions = table(schema, "membership_permissions");
        UUID owner = TestFixtures.createUser(jdbc, schema);
        UUID member = TestFixtures.createUser(jdbc, schema);
        UUID cabinet = TestFixtures.createCabinet(jdbc, schema, owner, null).cabinetId();
        TestFixtures.createMembership(jdbc, schema, cabinet, member, "MEMBER", "SECRETARY");
        UUID membership = jdbc.queryForObject("SELECT id FROM " + table(schema, "cabinet_memberships")
            + " WHERE cabinet_id = ? AND user_id = ?", UUID.class, cabinet, member);
        UUID deletionGrant = UUID.randomUUID();
        jdbc.update("INSERT INTO " + permissions + " (id, membership_id, permission_code, granted_at, granted_by)"
            + " VALUES (?, ?, 'DELETE_RECORDS', CURRENT_TIMESTAMP, ?)", deletionGrant, membership, owner);
        jdbc.update("INSERT INTO " + permissions
            + " (id, membership_id, permission_code, granted_at, granted_by, revoked_at)"
            + " VALUES (?, ?, 'READ_WRITE', now(), ?, now())", UUID.randomUUID(), membership, owner);
        String readGrants = "SELECT * FROM " + permissions + " ORDER BY id";
        String migrationHistory = table(schema, "flyway_schema_history");
        var grants = jdbc.queryForList(readGrants);
        var applied = jdbc.queryForList("SELECT * FROM " + migrationHistory + " ORDER BY installed_rank");

        try (var runtime = TestFixtures.createRuntimeDataSource(tenantSchema))
        {
            try (Connection connection = runtime.getConnection())
            {
                String impact = table(tenantSchema, "patient_deletion_impact") + "(uuid,uuid)";
                assertTrue(queryBoolean(connection, "SELECT pg_catalog.has_function_privilege(?, 'EXECUTE')", impact));
            }
            var readiness = new PermissionManagementReadiness(runtime, new PlatformProperties(schema));
            assertFalse(readiness.isWritePermissionReady());
            assertTrue(readiness.isDeletePermissionReady());

            assertEquals(1, platformFlyway(schema, "14").migrate().migrationsExecuted);
            platformFlyway(schema, "latest").validate();
            assertEquals(grants, jdbc.queryForList(readGrants));
            assertEquals(applied, jdbc.queryForList("SELECT * FROM " + migrationHistory
                + " WHERE version IS DISTINCT FROM '14' ORDER BY installed_rank"));
            assertTrue(readiness.isWritePermissionReady());
            assertTrue(readiness.isDeletePermissionReady());

            try (Connection connection = runtime.getConnection())
            {
                assertWritePermissionView(connection, schema, membership, owner, deletionGrant);
            }

            String writeView = table(schema, "read_write_permissions");
            jdbc.execute("REVOKE INSERT (granted_by) ON " + writeView + " FROM docukore_app");
            assertFalse(readiness.isWritePermissionReady());
            assertTrue(readiness.isDeletePermissionReady());
            jdbc.execute("GRANT INSERT (granted_by) ON " + writeView + " TO docukore_app");
            jdbc.execute("REVOKE UPDATE (revoked_at) ON " + table(schema, "record_deletion_permissions")
                + " FROM docukore_app");
            assertTrue(readiness.isWritePermissionReady());
            assertFalse(readiness.isDeletePermissionReady());
        }
    }

    private void assertWritePermissionView(Connection runtime, String schema, UUID membership, UUID owner,
        UUID deletionGrant) throws SQLException
    {
        String permissions = table(schema, "membership_permissions");
        String name = "read_write_permissions";
        String view = table(schema, name);
        assertNoTablePrivileges(runtime, view);
        assertFalse(queryBoolean(runtime, """
            SELECT EXISTS (
                SELECT 1 FROM pg_catalog.pg_class v CROSS JOIN LATERAL pg_catalog.aclexplode(v.relacl) acl
                WHERE v.oid = ?::regclass AND acl.grantee = 0
                UNION ALL
                SELECT 1 FROM pg_catalog.pg_attribute a CROSS JOIN LATERAL pg_catalog.aclexplode(a.attacl) acl
                WHERE a.attrelid = ?::regclass AND acl.grantee = 0
            )
            """, view, view));
        assertColumnPrivileges(runtime, schema, name, "SELECT", List.of("membership_id", "revoked_at"));
        assertColumnPrivileges(runtime, schema, name, "INSERT",
            List.of("id", "membership_id", "permission_code", "granted_at", "granted_by"));
        assertEditableColumns(runtime, schema, name, List.of("revoked_at"));
        runtime.setAutoCommit(false);
        try
        {
            String insert = "INSERT INTO " + view + " (id, membership_id, permission_code, granted_at, granted_by)"
                + " VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?) ON CONFLICT DO NOTHING";
            UUID first = UUID.randomUUID();
            assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + view
                + " WHERE membership_id = ? AND revoked_at IS NOT NULL", membership));
            assertEquals(0L, queryLong(runtime, "SELECT count(*) FROM " + view
                + " WHERE membership_id = ? AND revoked_at IS NULL", membership));
            assertEquals(1, update(runtime, insert, first, membership, "READ_WRITE", owner));
            assertEquals(0, update(runtime, insert, UUID.randomUUID(), membership, "READ_WRITE", owner));
            String revoke = "UPDATE " + view + " SET revoked_at = CURRENT_TIMESTAMP"
                + " WHERE membership_id = ? AND revoked_at IS NULL";
            assertEquals(1, update(runtime, revoke, membership));
            assertEquals(0, update(runtime, revoke, membership));
            assertEquals(1, update(runtime, insert, UUID.randomUUID(), membership, "READ_WRITE", owner));
            assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + permissions
                + " WHERE id = ? AND permission_code = 'READ_WRITE' AND revoked_at IS NOT NULL AND granted_by = ?",
                first, owner));
            assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + permissions
                + " WHERE id = ? AND permission_code = 'DELETE_RECORDS' AND revoked_at IS NULL", deletionGrant));

            deny(runtime, "44000", insert, UUID.randomUUID(), membership, "READ", owner);
            deny(runtime, "SELECT permission_code FROM " + view);
            deny(runtime, "UPDATE " + view + " SET permission_code = 'READ' WHERE false");
            deny(runtime, "DELETE FROM " + view + " WHERE false");
            deny(runtime, "INSERT INTO " + permissions + " SELECT * FROM " + permissions + " WHERE false");
            deny(runtime, "UPDATE " + permissions + " SET revoked_at = CURRENT_TIMESTAMP WHERE false");
            deny(runtime, "DELETE FROM " + permissions + " WHERE false");
        } finally
        {
            runtime.rollback();
        }
    }

    @Test
    void v14RuntimeCanDeleteOnlyTheFiveRecordTablesAndReadOnlyRequiredAlertColumns() throws SQLException
    {
        String schema = tenant("latest");
        String alerts = table(schema, "patient_medical_alerts");
        UUID patient = UUID.randomUUID();
        UUID cabinet = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(schema, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, 'V14-PROBE', 'Fictional', 'GrantProbe', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            patient, cabinet);
        jdbc.update("INSERT INTO " + table(schema, "consultations")
            + " (id, patient_id, consultation_date, created_at, updated_at) VALUES (?, ?, now(), now(), now())",
            UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + table(schema, "patient_allergies")
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, created_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional allergen', 'UNKNOWN', now())", UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + table(schema, "patient_conditions")
            + " (id, patient_id, condition_name, created_at, created_by)"
            + " VALUES (?, ?, 'Fictional condition', now(), ?)", UUID.randomUUID(), patient, UUID.randomUUID());
        jdbc.update("INSERT INTO " + alerts
            + " (id, patient_id, alert_type, alert_description, severity, effective_from, created_at, created_by)"
            + " VALUES (?, ?, 'PRECAUTION', 'Fictional alert', 'WARNING', now(), now(), ?)",
            UUID.randomUUID(), patient, UUID.randomUUID());
        try (Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertTableMatrix(runtime, schema, Map.of(
                "patients", DML,
                "patient_contacts", List.of("SELECT", "INSERT"),
                "audit_logs", List.of("SELECT", "INSERT"),
                "consultations", List.of("SELECT", "INSERT", "DELETE"),
                "patient_allergies", List.of("SELECT", "INSERT", "DELETE"),
                "patient_conditions", List.of("SELECT", "INSERT", "DELETE"),
                "patient_medical_alerts", List.of("DELETE"),
                "agenda_settings", List.of("SELECT"),
                "appointments", List.of("SELECT", "INSERT"),
                "appointment_events", List.of("SELECT", "INSERT")));
            assertEditableColumns(runtime, schema, "agenda_settings",
                List.of("time_zone", "initialized_by", "initialized_at"));
            assertEditableColumns(runtime, schema, "appointments", List.of(
                "starts_at", "ends_at", "duration_minutes", "status", "reason", "notes", "cancellation_reason",
                "version", "updated_at", "updated_by"));
            assertEditableColumns(runtime, schema, "appointment_events", List.of());
            assertEditableColumns(runtime, schema, "consultations", List.of("consultation_date", "note", "updated_at"));
            assertEditableColumns(runtime, schema, "patient_allergies", List.of(
                "allergen_type", "allergen_name", "reaction_severity", "reaction_description", "onset_date",
                "is_active", "notes", "updated_at"));
            assertEditableColumns(runtime, schema, "patient_conditions",
                List.of("condition_name", "note", "is_active", "updated_at"));
            assertEditableColumns(runtime, schema, "patient_contacts", List.of("is_current"));
            assertEditableColumns(runtime, schema, "patient_medical_alerts", List.of());
            assertColumnPrivileges(runtime, schema, "patient_medical_alerts", "SELECT",
                List.of("id", "patient_id", "alert_description", "is_active", "created_at"));
            assertColumnPrivileges(runtime, schema, "patient_medical_alerts", "INSERT", List.of());
            for (String name : List.of("patient_names", "patient_identifiers", "patient_administrative_identity",
                "patient_addresses", "patient_emergency_contacts"))
            {
                for (String privilege : List.of("SELECT", "INSERT", "UPDATE", "REFERENCES"))
                {
                    assertFalse(queryBoolean(runtime,
                        "SELECT pg_catalog.has_any_column_privilege(current_user, ?, ?)",
                        table(schema, name), privilege), name + " " + privilege);
                }
            }
            runtime.setAutoCommit(false);
            try
            {
                exerciseRuntimeDeletion(runtime, schema, patient, cabinet);
                deny(runtime, "SELECT alert_type FROM " + alerts);
                deny(runtime, "INSERT INTO " + alerts + " (id) VALUES (gen_random_uuid())");
                deny(runtime, "UPDATE " + alerts + " SET is_active = true WHERE false");
                deny(runtime, "TRUNCATE " + alerts);
                deny(runtime, "TRUNCATE " + table(schema, "patients"));
                deny(runtime, "DELETE FROM " + table(schema, "patient_contacts") + " WHERE false");
                deny(runtime, "UPDATE " + table(schema, "audit_logs") + " SET operation = 'DELETE'");
                deny(runtime, "DELETE FROM " + table(schema, "audit_logs"));
                deny(runtime, "TRUNCATE " + table(schema, "audit_logs"));
                assertHistoryDenied(runtime, schema, "flyway_schema_history_tenant");
            } finally
            {
                runtime.rollback();
            }
        }
    }

    @Test
    void futureMigratorTablesAndSequencesInBothSchemasReceiveOnlyExplicitDmlDefaults() throws SQLException
    {
        String tenantSchema = tenant("latest");
        for (String schema : List.of(platformSchema, tenantSchema))
        {
            jdbc.execute("CREATE SEQUENCE " + table(schema, "future_runtime_seq") + " START WITH 1");
            jdbc.execute("CREATE TABLE " + table(schema, "future_runtime_table")
                + " (id bigint PRIMARY KEY DEFAULT nextval('" + table(schema, "future_runtime_seq")
                + "'::regclass), probe_value integer NOT NULL)");
            assertMigratorOwnership(schema);
            try (Connection runtime = OwnedTestDatabase.runtimeConnection())
            {
                for (String privilege : TABLE_PRIVILEGES)
                {
                    assertEquals(DML.contains(privilege), queryBoolean(runtime,
                        "SELECT pg_catalog.has_table_privilege(current_user, ?, ?)",
                        table(schema, "future_runtime_table"), privilege), privilege);
                }
                assertSequencePrivileges(runtime, schema);
                runtime.setAutoCommit(false);
                try
                {
                    assertEquals(1, update(runtime, "INSERT INTO " + table(schema, "future_runtime_table")
                        + " (probe_value) VALUES (1)"));
                    assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM "
                        + table(schema, "future_runtime_table") + " WHERE probe_value = 1"));
                    assertEquals(1, update(runtime, "UPDATE " + table(schema, "future_runtime_table")
                        + " SET probe_value = 2 WHERE probe_value = 1"));
                    assertTrue(queryLong(runtime, "SELECT nextval(?::regclass)",
                        table(schema, "future_runtime_seq")) > 0);
                    assertTrue(queryLong(runtime, "SELECT currval(?::regclass)",
                        table(schema, "future_runtime_seq")) > 0);
                    assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM "
                        + table(schema, "future_runtime_seq")));
                    assertEquals(1, update(runtime, "DELETE FROM " + table(schema, "future_runtime_table")
                        + " WHERE probe_value = 2"));
                    deny(runtime, "SELECT setval('" + table(schema, "future_runtime_seq") + "'::regclass, 1)");
                    deny(runtime, "TRUNCATE " + table(schema, "future_runtime_table"));
                    deny(runtime, "ALTER TABLE " + table(schema, "future_runtime_table")
                        + " ADD COLUMN denied integer");
                } finally
                {
                    runtime.rollback();
                }
            }
        }
    }

    @Test
    void defaultsDoNotGrantAccessToAnUnmigratedSchema() throws SQLException
    {
        String schema = newSchema("unmigrated");
        jdbc.execute("CREATE TABLE " + table(schema, "ungranted_table") + " (id integer)");
        jdbc.execute("CREATE SEQUENCE " + table(schema, "ungranted_sequence"));
        try (Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_schema_privilege(current_user, ?, 'USAGE')", schema));
            Long tableOid = jdbc.queryForObject("SELECT ?::regclass::oid::bigint", Long.class,
                table(schema, "ungranted_table"));
            Long sequenceOid = jdbc.queryForObject("SELECT ?::regclass::oid::bigint", Long.class,
                table(schema, "ungranted_sequence"));
            for (String privilege : TABLE_PRIVILEGES)
            {
                assertFalse(queryBoolean(runtime,
                    "SELECT pg_catalog.has_table_privilege(current_user, ?::oid, ?)", tableOid, privilege));
            }
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_sequence_privilege(current_user, ?::oid, 'USAGE')", sequenceOid));
            runtime.setAutoCommit(false);
            try
            {
                deny(runtime, "SELECT * FROM " + table(schema, "ungranted_table"));
            } finally
            {
                runtime.rollback();
            }
        }
    }

    private void assertMigratorOwnership(String schema)
    {
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_namespace n "
            + "JOIN pg_catalog.pg_roles r ON r.oid = n.nspowner "
            + "WHERE n.nspname = ? AND r.rolname = 'docukore_test_runner'", Long.class, schema));
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_class c "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            + "JOIN pg_catalog.pg_roles r ON r.oid = c.relowner "
            + "WHERE n.nspname = ? AND r.rolname <> 'docukore_test_runner'", Long.class, schema));
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_proc p "
            + "JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace "
            + "JOIN pg_catalog.pg_roles r ON r.oid = p.proowner "
            + "WHERE n.nspname = ? AND r.rolname <> 'docukore_test_runner'", Long.class, schema));
    }

    private void assertTableMatrix(Connection runtime, String schema, Map<String, List<String>> grants)
        throws SQLException
    {
        List<String> tables = jdbc.queryForList(
            "SELECT tablename FROM pg_catalog.pg_tables WHERE schemaname = ?", String.class, schema);
        assertTrue(tables.containsAll(grants.keySet()));
        for (String name : tables)
        {
            List<String> allowed = grants.getOrDefault(name, List.of());
            for (String privilege : TABLE_PRIVILEGES)
            {
                assertEquals(allowed.contains(privilege), queryBoolean(runtime,
                    "SELECT pg_catalog.has_table_privilege(current_user, ?, ?)", table(schema, name), privilege),
                    name + " " + privilege);
            }
        }
    }

    private static void assertNoTablePrivileges(Connection runtime, String relation) throws SQLException
    {
        for (String privilege : TABLE_PRIVILEGES)
        {
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_table_privilege(current_user, ?, ?)", relation, privilege), privilege);
        }
    }

    private void assertEditableColumns(Connection runtime, String schema, String name, List<String> editable)
        throws SQLException
    {
        assertFalse(queryBoolean(runtime, "SELECT pg_catalog.has_any_column_privilege(current_user, ?, 'REFERENCES')",
            table(schema, name)), name);
        assertColumnPrivileges(runtime, schema, name, "UPDATE", editable);
    }

    private void assertColumnPrivileges(Connection runtime, String schema, String name, String privilege,
        List<String> allowed) throws SQLException
    {
        String qualified = table(schema, name);
        List<String> columns = jdbc.queryForList("SELECT column_name FROM information_schema.columns"
            + " WHERE table_schema = ? AND table_name = ?", String.class, schema, name);
        assertTrue(columns.containsAll(allowed), name);
        for (String column : columns)
        {
            assertEquals(allowed.contains(column), queryBoolean(runtime,
                "SELECT pg_catalog.has_column_privilege(current_user, ?, ?, ?)", qualified, column, privilege),
                name + "." + column + " " + privilege);
        }
    }

    private void exerciseRuntimeDeletion(Connection runtime, String schema, UUID patient, UUID cabinet)
        throws SQLException
    {
        String impact = table(schema, "patient_deletion_impact");
        String signature = impact + "(uuid,uuid)";
        assertTrue(queryBoolean(runtime,
            "SELECT pg_catalog.has_function_privilege(current_user, ?, 'EXECUTE')", signature));
        assertFalse(queryBoolean(runtime, """
            SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_proc p
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(p.proacl, pg_catalog.acldefault('f', p.proowner))) a
                WHERE p.oid = ?::regprocedure AND a.grantee = 0 AND a.privilege_type = 'EXECUTE')
            """, signature));
        assertTrue(queryBoolean(runtime, "SELECT consultations = 1 AND allergies = 1 AND conditions = 1"
            + " AND medical_alerts = 1 AND octet_length(fingerprint) = 32 FROM " + impact + "(?, ?)", cabinet,
            patient));
        assertEquals(0L, queryLong(runtime, "SELECT count(*) FROM " + impact + "(?, ?)", UUID.randomUUID(), patient));
        String alerts = table(schema, "patient_medical_alerts");
        assertTrue(queryBoolean(runtime, "SELECT id IS NOT NULL AND patient_id = ?"
            + " AND alert_description = 'Fictional alert' AND is_active AND created_at IS NOT NULL"
            + " FROM " + alerts + " WHERE patient_id = ?", patient, patient));
        for (String name : List.of("consultations", "patient_allergies", "patient_conditions",
            "patient_medical_alerts"))
        {
            assertEquals(1, update(runtime, "DELETE FROM " + table(schema, name) + " WHERE patient_id = ?", patient));
        }
        assertEquals(1, update(runtime, "DELETE FROM " + table(schema, "patients")
            + " WHERE id = ? AND cabinet_id = ?", patient, cabinet));
        assertEquals(0L, queryLong(runtime, "SELECT count(*) FROM " + impact + "(?, ?)", cabinet, patient));
    }

    private void assertSequencePrivileges(Connection runtime, String schema) throws SQLException
    {
        List<String> sequences = jdbc.queryForList(
            "SELECT sequencename FROM pg_catalog.pg_sequences WHERE schemaname = ?", String.class, schema);
        for (String sequence : sequences)
        {
            String qualified = table(schema, sequence);
            assertTrue(queryBoolean(runtime,
                "SELECT pg_catalog.has_sequence_privilege(current_user, ?, 'USAGE')", qualified));
            assertTrue(queryBoolean(runtime,
                "SELECT pg_catalog.has_sequence_privilege(current_user, ?, 'SELECT')", qualified));
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_sequence_privilege(current_user, ?, 'UPDATE')", qualified));
        }
    }

    private void exerciseRuntimeRegistration(Connection runtime) throws SQLException
    {
        UUID account = UUID.randomUUID();
        UUID registration = UUID.randomUUID();
        UUID cabinet = UUID.randomUUID();
        assertEquals(1, update(runtime, "INSERT INTO " + table(platformSchema, "users")
            + " (id, username, username_normalized, password_hash, deployment_mode, created_at,"
            + " activated_at, account_status) VALUES (?, 'grant-probe', 'grant-probe', 'fictional-hash',"
            + " 'local', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'ACTIVE')", account));
        assertEquals(1, update(runtime, "UPDATE " + table(platformSchema, "users")
            + " SET last_login_at = CURRENT_TIMESTAMP WHERE id = ?", account));
        assertEquals(1L, queryLong(runtime, "SELECT id FROM "
            + table(platformSchema, "installation_setup") + " WHERE id = 1 FOR UPDATE"));
        assertEquals(1, update(runtime, "UPDATE " + table(platformSchema, "installation_setup")
            + " SET first_owner_id = ?, completed_at = CURRENT_TIMESTAMP WHERE id = 1", account));
        assertEquals(1, update(runtime, "INSERT INTO " + table(platformSchema, "initial_cabinet_registrations")
            + " (id, account_id, idempotency_key, cabinet_name) VALUES (?, ?, ?, 'Fictional grant cabinet')",
            registration, account, UUID.randomUUID()));
        assertEquals(1L, queryLong(runtime, "SELECT 1 FROM "
            + table(platformSchema, "initial_cabinet_registrations") + " r JOIN "
            + table(platformSchema, "users") + " u ON u.id = r.account_id WHERE r.id = ? FOR UPDATE OF r, u",
            registration));
        long number = queryLong(runtime, "SELECT pg_catalog.nextval(?::regclass)",
            table(platformSchema, "cabinet_schema_number_seq"));
        String cabinetSchema = "cabinet" + String.format(java.util.Locale.ROOT, "%05d", number);
        assertEquals(1, update(runtime, "INSERT INTO " + table(platformSchema, "cabinet_schema_allocations")
            + " (reservation_id, cabinet_id, allocation_kind, schema_number, schema_name)"
            + " VALUES (?, ?, 'SEQUENTIAL', ?, ?)", UUID.randomUUID(), cabinet, number, cabinetSchema));
        assertEquals(1, update(runtime, "INSERT INTO " + table(platformSchema, "cabinets")
            + " (id, owner_id, name, schema_name, created_at)"
            + " VALUES (?, ?, 'Fictional grant cabinet', ?, CURRENT_TIMESTAMP)", cabinet, account, cabinetSchema));
        assertEquals(1, update(runtime, "UPDATE " + table(platformSchema, "initial_cabinet_registrations")
            + " SET cabinet_id = ? WHERE id = ?", cabinet, registration));
        UUID token = UUID.randomUUID();
        assertEquals(1, update(runtime, "INSERT INTO " + table(platformSchema, "email_verification_tokens")
            + " (id, registration_id, token_hash, expires_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP + interval '1 day')",
            token, registration, "a".repeat(64)));
        assertEquals(1, update(runtime, "UPDATE " + table(platformSchema, "email_verification_tokens")
            + " SET consumed_at = CURRENT_TIMESTAMP WHERE id = ?", token));
        assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM "
            + table(platformSchema, "cabinet_schema_allocations") + " WHERE cabinet_id = ?", cabinet));
    }

    private void exerciseSessionDml(Connection runtime) throws SQLException
    {
        String session = UUID.randomUUID().toString();
        assertEquals(1, update(runtime, "INSERT INTO " + table(platformSchema, "spring_session")
            + " (primary_id, session_id, creation_time, last_access_time, max_inactive_interval, expiry_time)"
            + " VALUES (?, ?, 1, 1, 60, 60001)", session, UUID.randomUUID().toString()));
        assertEquals(1, update(runtime, "INSERT INTO " + table(platformSchema, "spring_session_attributes")
            + " (session_primary_id, attribute_name, attribute_bytes) VALUES (?, 'probe', ?)",
            session, new byte[] {1}));
        assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM " + table(platformSchema, "spring_session")
            + " WHERE primary_id = ?", session));
        assertEquals(1L, queryLong(runtime, "SELECT count(*) FROM "
            + table(platformSchema, "spring_session_attributes") + " WHERE session_primary_id = ?", session));
        assertEquals(1, update(runtime, "UPDATE " + table(platformSchema, "spring_session")
            + " SET last_access_time = 2 WHERE primary_id = ?", session));
        assertEquals(1, update(runtime, "UPDATE " + table(platformSchema, "spring_session_attributes")
            + " SET attribute_bytes = ? WHERE session_primary_id = ?", new byte[] {2}, session));
        assertEquals(1, update(runtime, "DELETE FROM " + table(platformSchema, "spring_session_attributes")
            + " WHERE session_primary_id = ?", session));
        assertEquals(1, update(runtime, "DELETE FROM " + table(platformSchema, "spring_session")
            + " WHERE primary_id = ?", session));
    }

    private static void assertRole(Connection connection, String role) throws SQLException
    {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT current_user, session_user, current_database(), "
                 + "rolcanlogin, rolsuper, rolcreatedb, rolcreaterole, rolbypassrls, rolreplication "
                 + "FROM pg_catalog.pg_roles WHERE rolname = current_user"))
        {
            assertTrue(rows.next());
            assertEquals(role, rows.getString(1));
            assertEquals(role, rows.getString(2));
            assertEquals("docukore_test", rows.getString(3));
            assertTrue(rows.getBoolean(4));
            for (int index = 5; index <= 9; index++)
            {
                assertFalse(rows.getBoolean(index));
            }
        }
    }

    private static void assertSchemaPrivileges(Connection runtime, String schema) throws SQLException
    {
        assertTrue(queryBoolean(runtime,
            "SELECT pg_catalog.has_schema_privilege(current_user, ?, 'USAGE')", schema));
        assertFalse(queryBoolean(runtime,
            "SELECT pg_catalog.has_schema_privilege(current_user, ?, 'CREATE')", schema));
    }

    private static void assertHistoryDenied(Connection runtime, String schema, String history) throws SQLException
    {
        String qualified = table(schema, history);
        deny(runtime, "SELECT count(*) FROM " + qualified);
        deny(runtime, "INSERT INTO " + qualified + " SELECT * FROM " + qualified + " WHERE false");
        deny(runtime, "UPDATE " + qualified + " SET success = false WHERE false");
        deny(runtime, "DELETE FROM " + qualified + " WHERE false");
        deny(runtime, "TRUNCATE " + qualified);
    }

    private static void deny(Connection runtime, String sql) throws SQLException
    {
        deny(runtime, "42501", sql);
    }

    private static void deny(Connection runtime, String expectedSqlState, String sql, Object... parameters)
        throws SQLException
    {
        var savepoint = runtime.setSavepoint();
        try
        {
            SQLException failure = assertThrows(SQLException.class, () ->
            {
                try (var statement = prepare(runtime, sql, parameters))
                {
                    statement.execute();
                }
            });
            assertEquals(expectedSqlState, failure.getSQLState());
        } finally
        {
            runtime.rollback(savepoint);
            runtime.releaseSavepoint(savepoint);
        }
    }

    private static String table(String schema, String name)
    {
        if (!name.matches("[a-z][a-z0-9_]{0,62}"))
        {
            throw new IllegalArgumentException("Invalid test object identifier");
        }
        return OwnedTestDatabase.identifier(schema) + ".\"" + name + "\"";
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... parameters)
        throws SQLException
    {
        PreparedStatement statement = connection.prepareStatement(sql);
        try
        {
            for (int index = 0; index < parameters.length; index++)
            {
                statement.setObject(index + 1, parameters[index]);
            }
            return statement;
        } catch (SQLException failure)
        {
            statement.close();
            throw failure;
        }
    }

    private static int update(Connection connection, String sql, Object... parameters) throws SQLException
    {
        try (var statement = prepare(connection, sql, parameters))
        {
            return statement.executeUpdate();
        }
    }

    private static long queryLong(Connection connection, String sql, Object... parameters) throws SQLException
    {
        try (var statement = prepare(connection, sql, parameters);
             var rows = statement.executeQuery())
        {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    private static boolean queryBoolean(Connection connection, String sql, Object... parameters) throws SQLException
    {
        try (var statement = prepare(connection, sql, parameters);
             var rows = statement.executeQuery())
        {
            assertTrue(rows.next());
            return rows.getBoolean(1);
        }
    }
}

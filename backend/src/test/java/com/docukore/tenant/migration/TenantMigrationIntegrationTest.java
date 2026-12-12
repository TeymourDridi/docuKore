package com.docukore.tenant.migration;

import com.docukore.support.PostgresMigrationTest;
import com.docukore.support.OwnedTestDatabase;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TenantMigrationIntegrationTest extends PostgresMigrationTest
{

    /** Fixed cabinet UUID for test consistency. */
    private static final UUID CABINET = UUID.fromString("00000000-0000-0000-0000-000000000001");

    /** Test phone number. */
    private static final String PHONE = "+21698765432";

    private UUID patient(String schema, String number, Integer year, Integer month, Integer day, String precision)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patients "
            + "(id, cabinet_id, patient_number, legal_given_name, legal_family_name, "
            + "birth_year, birth_month, birth_day, birth_precision, created_at, updated_at) "
            + "VALUES (?, ?, ?, 'Fictional', 'Patient', ?, ?, ?, ?, now(), now())",
            id, CABINET, number, year, month, day, precision);
        return id;
    }

    private UUID patient(String schema, String number)
    {
        return patient(schema, number, null, null, null, "UNKNOWN");
    }

    private UUID contact(String schema, UUID patient, String type, String normalized, Boolean current)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patient_contacts "
            + "(id, patient_id, contact_type, value, value_normalized, is_current, created_at) "
            + "VALUES (?, ?, ?, 'original fictional input', ?, ?, now())",
            id, patient, type, normalized, current);
        return id;
    }

    private List<String> history(String schema)
    {
        return jdbc.queryForList(
            "SELECT version FROM " + schema
                + ".flyway_schema_history_tenant WHERE success AND version IS NOT NULL "
                + "ORDER BY installed_rank",
            String.class);
    }

    @Test
    void patientDocumentsUpgradePreservesHistoryAndEnforcesAssociationAndPrivileges()
    {
        String schema = tenant("18");
        UUID first = patient(schema, "DOC001");
        UUID second = patient(schema, "DOC002");
        UUID visit = consult(schema, first, "Fictional document visit.");
        var before = jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant ORDER BY installed_rank");
        assertEquals(1, tenantFlyway(schema, "19").migrate().migrationsExecuted);
        var after = jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant ORDER BY installed_rank");
        assertEquals(before, after.subList(0, before.size()));
        String insert = "INSERT INTO " + schema + ".patient_documents"
            + " (id, patient_id, consultation_id, upload_request_id, original_filename, declared_media_type,"
            + " uploaded_by, category, storage_provider, storage_key, storage_state)"
            + " VALUES (?, ?, ?, ?, 'fictional.pdf', 'application/pdf', ?, 'OTHER', 'FILESYSTEM', ?, 'UPLOADING')";
        UUID document = UUID.randomUUID();
        jdbc.update(insert, document, first, visit, UUID.randomUUID(), UUID.randomUUID(), document.toString());
        assertDatabaseError("23503", "patient_documents_consultation_patient_fk", () -> jdbc.update(insert,
            UUID.randomUUID(), second, visit, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID().toString()));
        assertFalse(jdbc.queryForObject("SELECT has_table_privilege('docukore_app', ?, 'DELETE')",
            Boolean.class, schema + ".patient_documents"));
        assertFalse(jdbc.queryForObject("SELECT has_column_privilege('docukore_app', ?, 'storage_key', 'UPDATE')",
            Boolean.class, schema + ".patient_documents"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + schema
            + ".patient_document_deletions", Integer.class));
    }

    @Test
    void documentLifecycleFunctionsDoNotGrantRuntimeDirectReceiptMutationOrDelete() throws Exception
    {
        String schema = tenant("latest");
        UUID parent = patient(schema, "DOC-PRIVILEGES");
        UUID document = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patient_documents"
            + " (id,patient_id,upload_request_id,original_filename,declared_media_type,uploaded_by,"
            + "storage_provider,storage_key,storage_state) VALUES (?,?,?,'fictional.png','image/png',?,"
            + "'FILESYSTEM',?,'UPLOADING')", document, parent, UUID.randomUUID(), UUID.randomUUID(),
            document.toString());
        try (var connection = OwnedTestDatabase.runtimeConnection(); var statement = connection.createStatement())
        {
            var denied = assertThrows(java.sql.SQLException.class,
                () -> statement.executeUpdate("DELETE FROM " + schema + ".patient_documents"));
            assertEquals("42501", denied.getSQLState());
            denied = assertThrows(java.sql.SQLException.class, () -> statement.executeUpdate("UPDATE " + schema
                + ".patient_documents SET storage_state='AVAILABLE' WHERE id='" + document + "'"));
            assertEquals("42501", denied.getSQLState());
            assertTrue(statement.executeQuery("SELECT " + schema + ".patient_document_candidate('" + document
                + "','AVAILABLE','image/png',10,'" + "a".repeat(64) + "',NULL,NULL,NULL)").next());
            try (var result = statement.executeQuery("SELECT " + schema + ".patient_document_discard_candidate('"
                + document + "')"))
            {
                assertTrue(result.next());
                assertFalse(result.getBoolean(1));
            }
        }
        assertEquals("AVAILABLE", jdbc.queryForObject("SELECT storage_state FROM " + schema
            + ".patient_documents WHERE id=?", String.class, document));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".patient_documents", Integer.class));
    }

    @Test
    void documentUploadAttemptJournalPreservesReceiptsAndRestrictsCleanup() throws Exception
    {
        String schema = tenant("19");
        UUID parent = patient(schema, "DOC-ATTEMPTS");
        UUID document = UUID.randomUUID();
        String documents = schema + ".patient_documents";
        String attempts = schema + ".patient_document_upload_attempts";
        jdbc.update("INSERT INTO " + documents
            + " (id,patient_id,upload_request_id,original_filename,declared_media_type,uploaded_by,"
            + "storage_provider,storage_key,storage_state) VALUES (?,?,?,'fictional.pdf','application/pdf',?,"
            + "'FILESYSTEM',?,'UPLOADING')", document, parent, UUID.randomUUID(), UUID.randomUUID(),
            document.toString());
        var receipt = jdbc.queryForList("SELECT * FROM " + documents);
        var before = jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant ORDER BY installed_rank");
        assertEquals(1, tenantFlyway(schema, "20").migrate().migrationsExecuted);
        assertEquals(receipt, jdbc.queryForList("SELECT * FROM " + documents));
        var after = jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant ORDER BY installed_rank");
        assertEquals(before, after.subList(0, before.size()));
        assertEquals("20", history(schema).getLast());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + attempts, Integer.class));
        assertEquals(List.of("id"), jdbc.queryForList(
            "SELECT k.column_name FROM information_schema.table_constraints c"
                + " JOIN information_schema.key_column_usage k USING (table_schema, table_name, constraint_name)"
                + " WHERE c.table_schema=? AND c.table_name='patient_document_upload_attempts'"
                + " AND c.constraint_type='PRIMARY KEY'", String.class, schema));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_indexes WHERE schemaname=?"
            + " AND indexname IN ('patient_document_upload_attempts_document_idx',"
            + "'patient_document_upload_attempts_pending_idx')", Integer.class, schema));
        for (String privilege : List.of("SELECT", "INSERT"))
        {
            assertTrue(jdbc.queryForObject("SELECT has_table_privilege('docukore_app', ?, ?)",
                Boolean.class, attempts, privilege));
        }
        for (String privilege : List.of("UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER"))
        {
            assertFalse(jdbc.queryForObject("SELECT has_table_privilege('docukore_app', ?, ?)",
                Boolean.class, attempts, privilege));
        }
        for (String function : List.of("patient_document_remove_attempt(uuid)",
            "patient_document_remove(uuid,uuid)", "patient_document_discard_candidate(uuid)"))
        {
            assertTrue(jdbc.queryForObject("SELECT has_function_privilege('docukore_app', ?, 'EXECUTE')",
                Boolean.class, schema + "." + function));
        }
        UUID attempt = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID instance = UUID.randomUUID();
        try (var connection = OwnedTestDatabase.runtimeConnection(); var statement = connection.createStatement())
        {
            assertEquals(1, statement.executeUpdate("INSERT INTO " + attempts
                + " (id,document_id,owner_id,instance_id,storage_provider,storage_key,writer_state,provider_phase)"
                + " VALUES ('" + attempt + "','" + document + "','" + owner + "','" + instance
                + "','FILESYSTEM','" + document + "','RESERVED','IDLE')"));
            for (String column : List.of("id", "document_id", "owner_id", "instance_id", "storage_provider",
                "storage_key", "created_at"))
            {
                var denied = assertThrows(java.sql.SQLException.class, () -> statement.executeUpdate(
                    "UPDATE " + attempts + " SET " + column + "=" + column));
                assertEquals("42501", denied.getSQLState(), column);
            }
            var denied = assertThrows(java.sql.SQLException.class,
                () -> statement.executeUpdate("DELETE FROM " + attempts));
            assertEquals("42501", denied.getSQLState());
            assertEquals(1, statement.executeUpdate("UPDATE " + attempts
                + " SET writer_state='ACTIVE',provider_phase='CREATING',multipart_upload_id='fictional-multipart',"
                + "updated_at=now() WHERE id='" + attempt + "' AND writer_state='RESERVED' AND cancelled=false"));
            assertEquals(1, statement.executeUpdate("UPDATE " + attempts
                + " SET writer_state='RESERVED',cancelled=true,updated_at=now() WHERE id='" + attempt + "'"));
            assertEquals(0, statement.executeUpdate("UPDATE " + attempts
                + " SET writer_state='ACTIVE',updated_at=now() WHERE id='" + attempt
                + "' AND writer_state='RESERVED' AND cancelled=false"));
            try (var result = statement.executeQuery("SELECT owner_id,instance_id,cancelled FROM " + attempts))
            {
                assertTrue(result.next());
                assertEquals(owner, result.getObject(1, UUID.class));
                assertEquals(instance, result.getObject(2, UUID.class));
                assertTrue(result.getBoolean(3));
            }
        }
        assertDatabaseError("23502", null,
            () -> jdbc.update("UPDATE " + attempts + " SET owner_id=NULL WHERE id=?", attempt));
        assertDatabaseError("23514", "patient_document_upload_attempts_writer_state_check",
            () -> jdbc.update("UPDATE " + attempts + " SET writer_state='UNKNOWN' WHERE id=?", attempt));
        assertDatabaseError("23514", "patient_document_upload_attempts_provider_phase_check",
            () -> jdbc.update("UPDATE " + attempts + " SET provider_phase='UNKNOWN' WHERE id=?", attempt));
        assertDatabaseError("23514", "patient_document_upload_attempts_provider_check",
            () -> jdbc.update("UPDATE " + attempts + " SET storage_provider='UNKNOWN' WHERE id=?", attempt));
        assertDatabaseError("23514", "patient_document_upload_attempts_key_check",
            () -> jdbc.update("UPDATE " + attempts + " SET storage_key='   ' WHERE id=?", attempt));
        assertDatabaseError("23503", "patient_document_upload_attempts_document_fk",
            () -> jdbc.update("UPDATE " + attempts + " SET document_id=? WHERE id=?", UUID.randomUUID(), attempt));
        assertDatabaseError("23001", "patient_document_upload_attempts_document_fk",
            () -> jdbc.update("DELETE FROM " + documents + " WHERE id=?", document));
        assertFalse(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove_attempt(?)",
            Boolean.class, attempt));
        assertFalse(jdbc.queryForObject("SELECT " + schema + ".patient_document_discard_candidate(?)",
            Boolean.class, document));
        jdbc.update("UPDATE " + attempts + " SET writer_state='SETTLED',provider_phase='COMPLETED' WHERE id=?",
            attempt);
        assertFalse(jdbc.queryForObject("SELECT " + schema + ".patient_document_discard_candidate(?)",
            Boolean.class, document));
        assertTrue(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove_attempt(?)",
            Boolean.class, attempt));
        jdbc.update("INSERT INTO " + attempts
            + " (id,document_id,owner_id,instance_id,storage_provider,storage_key,writer_state,provider_phase)"
            + " VALUES (?,?,?,?,'FILESYSTEM',?,'SETTLED','COMPLETED')",
            attempt, document, owner, instance, document.toString());
        assertTrue(jdbc.queryForObject("SELECT " + schema
            + ".patient_document_candidate(?,'AVAILABLE','application/pdf',10,?,NULL,NULL,NULL)",
            Boolean.class, document, "a".repeat(64)));
        assertFalse(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove_attempt(?)",
            Boolean.class, attempt));
        UUID replay = UUID.randomUUID();
        String insertAttempt = "INSERT INTO " + attempts
            + " (id,document_id,owner_id,instance_id,storage_provider,storage_key,writer_state,provider_phase)"
            + " VALUES (?,?,?,?,'FILESYSTEM',?,'SETTLED','IDLE')";
        assertDatabaseError("23505", "patient_document_upload_attempts_storage_key", () -> jdbc.update(insertAttempt,
            replay, document, owner, instance, document.toString()));
        jdbc.update(insertAttempt, replay, document, owner, instance, replay.toString());
        assertTrue(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove_attempt(?)",
            Boolean.class, replay));
        jdbc.update("UPDATE " + documents + " SET storage_state='DELETING' WHERE id=?", document);
        assertFalse(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove_attempt(?)",
            Boolean.class, attempt));
        UUID operation = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patient_document_deletions"
            + " (id,target_kind,patient_id,accepted_by,impact_fingerprint,state)"
            + " VALUES (?,'PATIENT',?,?,?,'CLEANING')",
            operation, parent, UUID.randomUUID(), new byte[]{1});
        assertFalse(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove(?,?)",
            Boolean.class, document, operation));
        jdbc.update("UPDATE " + attempts + " SET writer_state='UNCERTAIN' WHERE id=?", attempt);
        assertFalse(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove_attempt(?)",
            Boolean.class, attempt));
        jdbc.update("UPDATE " + attempts + " SET writer_state='SETTLED' WHERE id=?", attempt);
        assertTrue(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove_attempt(?)",
            Boolean.class, attempt));
        assertTrue(jdbc.queryForObject("SELECT " + schema + ".patient_document_remove(?,?)",
            Boolean.class, document, operation));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + attempts, Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + documents, Integer.class));
    }

    @Test
    void writerSettlementUpgradePreservesHistoryAndNeverInventsErasureEvidence()
    {
        String schema = tenant("20");
        String attempts = schema + ".patient_document_upload_attempts";
        UUID patient = patient(schema, "DOC-LEGACY");
        UUID missing = document(schema, patient, null, "DELETING");
        UUID old = document(schema, patient, null, "DELETING");
        UUID orphan = document(schema, patient(schema, "DOC-LEGACY-ORPHAN"), null, "FAILED");
        UUID operation = deletion(schema, patient, null, UUID.randomUUID());
        String legacyInsert = "INSERT INTO " + attempts
            + " (id,document_id,owner_id,instance_id,storage_provider,storage_key,writer_state,provider_phase)"
            + " VALUES (?,?,?,?,'FILESYSTEM',?,'SETTLED','COMPLETED')";
        UUID lost = UUID.randomUUID();
        jdbc.update(legacyInsert, lost, missing, UUID.randomUUID(), UUID.randomUUID(), missing.toString());
        // V20 allowed an accepted deletion to consume its settled primary before removing metadata.
        assertTrue(guard(schema, "patient_document_remove_attempt", lost));
        UUID legacy = UUID.randomUUID();
        jdbc.update(legacyInsert, legacy, old, UUID.randomUUID(), UUID.randomUUID(), old.toString());
        String history = "SELECT * FROM " + schema + ".flyway_schema_history_tenant ORDER BY installed_rank";
        String documents = "SELECT * FROM " + schema + ".patient_documents ORDER BY id";
        var before = jdbc.queryForList(history);
        var metadata = jdbc.queryForList(documents);
        var journal = jdbc.queryForMap("SELECT * FROM " + attempts + " WHERE id=?", legacy);

        assertEquals(1, tenantFlyway(schema, "21").migrate().migrationsExecuted);
        assertEquals(before, jdbc.queryForList(history).subList(0, before.size()));
        assertEquals("21", history(schema).getLast());
        assertEquals(metadata, jdbc.queryForList(documents));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + attempts, Integer.class));
        var upgraded = jdbc.queryForMap("SELECT * FROM " + attempts + " WHERE id=?", legacy);
        journal.forEach((key, value) -> assertEquals(value, upgraded.get(key), key));
        assertEquals(false, upgraded.get("single_dispatch"));
        assertEquals(false, upgraded.get("erased"));
        assertEquals(false, upgraded.get("scratch_clean"));
        // A still-running V20 binary does not gain the new writer protocol by omitting its declaration.
        UUID late = UUID.randomUUID();
        jdbc.update(legacyInsert, late, old, UUID.randomUUID(), UUID.randomUUID(), late.toString());
        assertFalse(jdbc.queryForObject("SELECT single_dispatch FROM " + attempts + " WHERE id=?",
            Boolean.class, late));
        assertDatabaseError("23514", "patient_document_attempt_erased_check", () -> markErased(schema, legacy));
        assertFalse(guard(schema, "patient_document_remove", missing, operation));
        assertFalse(guard(schema, "patient_document_remove", old, operation));
        assertFalse(guard(schema, "patient_document_discard_candidate", orphan));
        assertFalse(guard(schema, "patient_document_remove_targets", operation, CABINET));
        assertEquals(metadata, jdbc.queryForList(documents));
    }

    @Test
    void boundedRecoveryUpgradePreservesOutstandingCallsAndDoesNotGrantErasure()
    {
        String schema = tenant("21");
        String attempts = schema + ".patient_document_upload_attempts";
        UUID patient = patient(schema, "DOC-REVIEW");
        UUID document = document(schema, patient, null, "DELETING");
        UUID volume = UUID.randomUUID();
        UUID local = attempt(schema, document, "FILESYSTEM", document, volume);
        UUID remote = attempt(schema, document, "S3", UUID.randomUUID(), volume);
        markErased(schema, local);
        jdbc.update("UPDATE " + attempts + " SET writer_state='UNCERTAIN',provider_phase='TRANSFERRING',"
            + "part_number=2,multipart_upload_id='fictional-session',cancelled=true WHERE id=?", remote);
        UUID operation = deletion(schema, patient, null, UUID.randomUUID());
        var previousHistory = history(schema);
        var before = jdbc.queryForMap("SELECT * FROM " + attempts + " WHERE id=?", remote);

        assertEquals(1, tenantFlyway(schema, "22").migrate().migrationsExecuted);
        assertEquals(previousHistory, history(schema).subList(0, previousHistory.size()));
        var current = jdbc.queryForMap("SELECT * FROM " + attempts + " WHERE id=?", remote);
        before.forEach((key, value) -> assertEquals(value, current.get(key), key));
        assertEquals("UNTRIED", current.get("settlement_recovery"));
        assertTrue(jdbc.queryForObject("SELECT erased FROM " + attempts + " WHERE id=?", Boolean.class, local));
        assertDatabaseError("23514", "patient_document_settlement_recovery_check", () -> jdbc.update(
            "UPDATE " + attempts + " SET settlement_recovery='NEEDS_MANUAL_REVIEW' WHERE id=?", local));
        String function = schema + ".patient_document_deletions_due(uuid,text)";
        assertTrue(jdbc.queryForObject("SELECT has_function_privilege('docukore_app',?,'EXECUTE')",
            Boolean.class, function));
        assertFalse(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_proc p,"
            + " LATERAL pg_catalog.aclexplode(p.proacl) acl WHERE p.oid=?::regprocedure AND acl.grantee=0"
            + " AND acl.privilege_type='EXECUTE')", Boolean.class, function));
        assertTrue(jdbc.queryForObject("SELECT has_column_privilege('docukore_app',?,'settlement_recovery','UPDATE')",
            Boolean.class, attempts));
        assertFalse(jdbc.queryForObject("SELECT has_column_privilege('docukore_app',?,'settlement_recovery','INSERT')",
            Boolean.class, attempts));
        String due = "SELECT EXISTS (SELECT 1 FROM " + schema + ".patient_document_deletions_due(?,?)"
            + " WHERE operation_id=?)";
        assertFalse(jdbc.queryForObject(due, Boolean.class, volume, "FILESYSTEM", operation));
        assertTrue(jdbc.queryForObject(due, Boolean.class, volume, "S3", operation));
        jdbc.update("UPDATE " + attempts + " SET settlement_recovery='NEEDS_MANUAL_REVIEW',recover_after=now()"
            + " WHERE id=?", remote);
        assertFalse(jdbc.queryForObject(due, Boolean.class, volume, "S3", operation));
        assertFalse(guard(schema, "patient_document_erasure_ready", document));
        assertFalse(guard(schema, "patient_document_remove_targets", operation, CABINET));
        assertEquals(2, rowCount(schema, "patient_document_upload_attempts"));
        assertEquals(0, rowCount(schema, "audit_logs"));
    }

    @Test
    void guardedRemovalRequiresEveryReceiptAndRollsBackWithItsAudit() throws Exception
    {
        String schema = tenant("21");
        UUID patient = patient(schema, "DOC-GUARD");
        UUID visit = consult(schema, patient, "Fictional scoped visit.");
        UUID outside = document(schema, patient, null, "DELETING");
        UUID first = document(schema, patient, visit, "DELETING");
        UUID second = document(schema, patient, visit, "DELETING");
        UUID actor = UUID.randomUUID();
        UUID operation = deletion(schema, patient, visit, actor);
        UUID primary = attempt(schema, first, "FILESYSTEM", first);
        UUID replay = attempt(schema, first, "FILESYSTEM", UUID.randomUUID());
        // Right key, wrong provider: not the immutable primary, even if positively erased.
        UUID wrongProvider = attempt(schema, second, "S3", second);
        markErased(schema, primary);
        markErased(schema, wrongProvider);
        assertFalse(guard(schema, "patient_document_erasure_ready", first));
        assertFalse(guard(schema, "patient_document_erasure_ready", second));
        assertFalse(guard(schema, "patient_document_remove", first, operation));
        assertFalse(guard(schema, "patient_document_remove", second, operation));
        markErased(schema, replay);
        assertTrue(guard(schema, "patient_document_erasure_ready", first));
        assertFalse(guard(schema, "patient_document_remove_targets", operation, CABINET));
        assertEquals(3, rowCount(schema, "patient_documents"));
        assertEquals(3, rowCount(schema, "patient_document_upload_attempts"));
        assertEquals(0, rowCount(schema, "audit_logs"));

        UUID secondPrimary = attempt(schema, second, "FILESYSTEM", second);
        markErased(schema, secondPrimary);
        String operations = schema + ".patient_document_deletions";
        jdbc.update("UPDATE " + operations + " SET state='PENDING' WHERE id=?", operation);
        assertFalse(guard(schema, "patient_document_remove", first, operation));
        assertFalse(guard(schema, "patient_document_remove_targets", operation, CABINET));
        jdbc.update("UPDATE " + operations + " SET state='CLEANING' WHERE id=?", operation);
        assertFalse(guard(schema, "patient_document_remove_targets", operation, UUID.randomUUID()));
        UUID otherVisit = consult(schema, patient, "Fictional unrelated visit.");
        UUID wrongTarget = deletion(schema, patient, otherVisit, actor);
        assertFalse(guard(schema, "patient_document_remove", first, wrongTarget));
        assertFalse(guard(schema, "patient_document_remove", outside, operation));
        String audit = schema + ".audit_logs";
        jdbc.execute("ALTER TABLE " + audit + " ADD CONSTRAINT fixture_reject_document_audit"
            + " CHECK (entity_type <> 'document')");
        try (var connection = OwnedTestDatabase.runtimeConnection(); var sql = connection.createStatement())
        {
            connection.setAutoCommit(false);
            try
            {
                var failure = assertThrows(java.sql.SQLException.class,
                    () -> runtimeGuard(sql, schema, "patient_document_remove_targets", operation, CABINET));
                assertEquals("23514", failure.getSQLState());
                connection.rollback();
                assertEquals(3, rowCount(schema, "patient_documents"));
                assertEquals(4, rowCount(schema, "patient_document_upload_attempts"));
                assertEquals(0, rowCount(schema, "audit_logs"));
                jdbc.execute("ALTER TABLE " + audit + " DROP CONSTRAINT fixture_reject_document_audit");
                for (UUID id : List.of(primary, replay, secondPrimary, wrongProvider))
                {
                    assertFalse(runtimeGuard(sql, schema, "patient_document_remove_attempt", id));
                }
                assertTrue(runtimeGuard(sql, schema, "patient_document_remove", first, operation));
                connection.rollback();
                assertTrue(runtimeGuard(sql, schema, "patient_document_remove_targets", operation, CABINET));
                // A later parent/audit failure must roll both the deletes and their document audits back.
                connection.rollback();
                assertEquals(3, rowCount(schema, "patient_documents"));
                assertEquals(4, rowCount(schema, "patient_document_upload_attempts"));
                assertEquals(0, rowCount(schema, "audit_logs"));
                assertTrue(runtimeGuard(sql, schema, "patient_document_remove_targets", operation, CABINET));
                connection.commit();
            } finally
            {
                connection.rollback();
            }
        }
        assertEquals(List.of(outside), jdbc.queryForList("SELECT id FROM " + schema + ".patient_documents",
            UUID.class));
        assertEquals(0, rowCount(schema, "patient_document_upload_attempts"));
        assertEquals(2, rowCount(schema, "audit_logs"));
        assertEquals(2, jdbc.queryForObject("SELECT count(DISTINCT entity_id) FROM " + schema + ".audit_logs"
            + " WHERE cabinet_id=? AND user_id=? AND user_role='OWNER' AND entity_type='document'"
            + " AND operation='DELETE' AND entity_id IN (?,?)", Integer.class, CABINET, actor, first, second));
        UUID parentOperation = deletion(schema, patient, null, actor);
        assertFalse(guard(schema, "patient_document_remove_targets", parentOperation, CABINET));
        markErased(schema, attempt(schema, outside, "FILESYSTEM", outside));
        assertTrue(guard(schema, "patient_document_remove_targets", parentOperation, CABINET));
        assertEquals(0, rowCount(schema, "patient_documents"));
        assertEquals(3, rowCount(schema, "audit_logs"));
    }

    @Test
    void deletionDiscoveryRoutesOnlyTargetedWorkToItsOwnerAndHonorsRetryAndClaimClocks()
    {
        String schema = tenant("21");
        String operations = schema + ".patient_document_deletions";
        String attempts = schema + ".patient_document_upload_attempts";
        UUID patient = patient(schema, "DOC-DISCOVERY");
        UUID visit = consult(schema, patient, "Fictional scheduled visit.");
        UUID linked = document(schema, patient, visit, "DELETING");
        UUID general = document(schema, patient, null, "DELETING");
        UUID local = UUID.randomUUID();
        UUID remote = UUID.randomUUID();
        UUID remoteAttempt = attempt(schema, linked, "FILESYSTEM", linked, remote);
        attempt(schema, general, "FILESYSTEM", general, local);
        UUID operation = deletion(schema, patient, visit, UUID.randomUUID());
        jdbc.update("UPDATE " + operations + " SET state='PENDING' WHERE id=?", operation);

        assertTrue(due(schema, remote, operation));
        assertFalse(due(schema, local, operation));
        jdbc.update("UPDATE " + operations + " SET retry_at=now()-interval '1 minute' WHERE id=?", operation);
        assertFalse(due(schema, remote, operation)); // This attempt's next ordinary probe is still in the future.
        jdbc.update("UPDATE " + attempts + " SET recover_after=now() WHERE id=?", remoteAttempt);
        assertTrue(due(schema, remote, operation));
        jdbc.update("UPDATE " + operations + " SET retry_at=now()+interval '1 day' WHERE id=?", operation);
        assertFalse(due(schema, remote, operation));
        jdbc.update("UPDATE " + attempts + " SET recover_after=now()+interval '1 day' WHERE id=?", remoteAttempt);
        jdbc.update("UPDATE " + operations + " SET retry_at=NULL WHERE id=?", operation);
        assertTrue(due(schema, remote, operation)); // Explicit retry does not wait for a previous probe's lease.
        jdbc.update("UPDATE " + operations + " SET state='CLEANING',claim_id=?,claimed_until=now()+interval '1 day'"
            + " WHERE id=?", UUID.randomUUID(), operation);
        assertFalse(due(schema, remote, operation));
        jdbc.update("UPDATE " + operations + " SET claimed_until=now()-interval '1 minute' WHERE id=?", operation);
        assertTrue(due(schema, remote, operation));

        markErased(schema, remoteAttempt);
        assertTrue(due(schema, local, operation)); // No unfinished new-protocol work: any owner may finalize.
        jdbc.update("INSERT INTO " + attempts
            + " (id,document_id,owner_id,instance_id,storage_provider,storage_key,writer_state,provider_phase)"
            + " VALUES (?,?,?,?,'FILESYSTEM',?,'UNCERTAIN','CREATING')", UUID.randomUUID(), linked, remote,
            UUID.randomUUID(), UUID.randomUUID().toString());
        assertTrue(due(schema, local, operation));
        assertFalse(guard(schema, "patient_document_erasure_ready", linked)); // Legacy discovery is not proof.
        UUID patientOperation = deletion(schema, patient, null, UUID.randomUUID());
        assertTrue(due(schema, local, patientOperation));
        assertFalse(due(schema, remote, patientOperation));
    }

    @Test
    void reservationExpiryAndReceiptPrivilegesAreIndependentOfRecoveryProbes() throws Exception
    {
        String schema = tenant("21");
        String table = schema + ".patient_document_upload_attempts";
        UUID patient = patient(schema, "DOC-RESERVATION");
        UUID orphan = document(schema, patient, null, "UPLOADING");
        UUID primary = attempt(schema, orphan, "FILESYSTEM", orphan);
        UUID replay = attempt(schema, orphan, "FILESYSTEM", UUID.randomUUID());
        assertTrue(jdbc.queryForObject("SELECT reserve_until=created_at+interval '15 minutes' FROM " + table
            + " WHERE id=?", Boolean.class, primary));
        for (String column : List.of("reserved_by", "single_dispatch", "reserve_until", "storage_provider",
            "storage_key", "owner_id", "document_id"))
        {
            assertFalse(jdbc.queryForObject("SELECT has_column_privilege('docukore_app', ?, ?, 'UPDATE')",
                Boolean.class, table, column));
        }
        for (String column : List.of("reserve_until", "erased", "scratch_clean"))
        {
            assertFalse(jdbc.queryForObject("SELECT has_column_privilege('docukore_app', ?, ?, 'INSERT')",
                Boolean.class, table, column));
        }
        assertFalse(jdbc.queryForObject("SELECT has_function_privilege('docukore_app', ?, 'EXECUTE')",
            Boolean.class, schema + ".patient_document_finalize_erasure(uuid,uuid,uuid)"));
        for (String function : List.of("patient_document_erasure_ready(uuid)", "patient_document_remove(uuid,uuid)",
            "patient_document_deletions_due(uuid)", "patient_document_remove_targets(uuid,uuid)",
            "patient_document_discard_candidate(uuid)",
            "patient_document_remove_attempt(uuid)"))
        {
            String name = schema + "." + function;
            assertTrue(jdbc.queryForObject("SELECT has_function_privilege('docukore_app', ?, 'EXECUTE')",
                Boolean.class, name));
            assertFalse(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_proc p,"
                + " LATERAL pg_catalog.aclexplode(COALESCE(p.proacl,pg_catalog.acldefault('f',p.proowner))) acl"
                + " WHERE p.oid=?::regprocedure AND acl.grantee=0 AND acl.privilege_type='EXECUTE')",
                Boolean.class, name));
        }
        try (var connection = OwnedTestDatabase.runtimeConnection(); var sql = connection.createStatement())
        {
            assertEquals(1, sql.executeUpdate("UPDATE " + table + " SET recover_after=now()-interval '1 day' WHERE id='"
                + primary + "'"));
            var denied = assertThrows(java.sql.SQLException.class, () -> sql.executeUpdate("DELETE FROM " + table));
            assertEquals("42501", denied.getSQLState());
            assertFalse(runtimeGuard(sql, schema, "patient_document_remove_attempt", replay));
            markErased(schema, primary);
            assertFalse(runtimeGuard(sql, schema, "patient_document_remove_attempt", primary));
            assertFalse(runtimeGuard(sql, schema, "patient_document_discard_candidate", orphan));
            markErased(schema, replay);
            assertTrue(runtimeGuard(sql, schema, "patient_document_remove_attempt", replay));
            assertTrue(jdbc.queryForObject("SELECT reserve_until=created_at+interval '15 minutes' AND"
                + " recover_after<created_at FROM " + table + " WHERE id=?", Boolean.class, primary));
            assertTrue(runtimeGuard(sql, schema, "patient_document_discard_candidate", orphan));
        }
        assertEquals(0, rowCount(schema, "patient_documents"));
        assertEquals(0, rowCount(schema, "patient_document_upload_attempts"));
    }

    private UUID document(String schema, UUID patient, UUID visit, String state)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patient_documents (id,patient_id,consultation_id,upload_request_id,"
            + "original_filename,declared_media_type,uploaded_by,storage_provider,storage_key,storage_state)"
            + " VALUES (?,?,?,?,'fictional.pdf','application/pdf',?,'FILESYSTEM',?,?)",
            id, patient, visit, UUID.randomUUID(), UUID.randomUUID(), id.toString(), state);
        return id;
    }

    private UUID deletion(String schema, UUID patient, UUID visit, UUID actor)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patient_document_deletions"
            + " (id,target_kind,patient_id,consultation_id,accepted_by,impact_fingerprint,state)"
            + " VALUES (?,?,?,?,?,?,'CLEANING')", id, visit == null ? "PATIENT" : "CONSULTATION", patient, visit,
            actor, new byte[]{1});
        return id;
    }

    private UUID attempt(String schema, UUID document, String provider, UUID key)
    {
        return attempt(schema, document, provider, key, UUID.randomUUID());
    }

    private UUID attempt(String schema, UUID document, String provider, UUID key, UUID owner)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".patient_document_upload_attempts"
            + " (id,document_id,owner_id,instance_id,storage_provider,storage_key,writer_state,provider_phase,"
            + "reserved_by,single_dispatch) VALUES (?,?,?,?,?,?,'RESERVED','IDLE',?,true)", id, document,
            owner, UUID.randomUUID(), provider, key.toString(), UUID.randomUUID());
        return id;
    }

    private boolean due(String schema, UUID owner, UUID operation)
    {
        return jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + schema
            + ".patient_document_deletions_due(?) WHERE operation_id=?)", Boolean.class, owner, operation);
    }

    private void markErased(String schema, UUID id)
    {
        assertEquals(1, jdbc.update("UPDATE " + schema + ".patient_document_upload_attempts SET cancelled=true,"
            + "writer_state='SETTLED',provider_phase='IDLE',scratch_clean=true,erased=true WHERE id=?", id));
    }

    private boolean guard(String schema, String function, UUID... args)
    {
        return jdbc.queryForObject("SELECT " + schema + "." + function + (args.length == 1 ? "(?)" : "(?,?)"),
            Boolean.class, (Object[]) args);
    }

    private static boolean runtimeGuard(Statement sql, String schema, String function, UUID... args) throws Exception
    {
        String literals = "'" + String.join("','", Arrays.stream(args).map(UUID::toString).toList()) + "'";
        try (var result = sql.executeQuery("SELECT " + schema + "." + function + "(" + literals + ")"))
        {
            assertTrue(result.next());
            return result.getBoolean(1);
        }
    }

    private int rowCount(String schema, String table)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + "." + table, Integer.class);
    }

    @Test
    void freshSchemasHaveTwentyEightTablesAndIndependentTwentyThreeVersionHistories()
    {
        String first = tenant("latest");
        String second = tenant("latest");
        assertEquals(List.of(
            "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15", "16", "17", "18", "19",
            "20", "21", "22", "23"),
            history(first));
        assertEquals(history(first), history(second));
        assertEquals(28, jdbc.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_schema = ? "
                + "AND table_type = 'BASE TABLE' AND table_name <> 'flyway_schema_history_tenant'",
            Integer.class, first));
        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_schema = ? "
                + "AND table_name IN ('patients', 'consultations', 'patient_conditions', 'prescription_designs')",
            Integer.class, platformSchema));
    }

    @Test
    void prescriptionDesignUpgradePreservesConsultationsAndBothMigrationHistories()
    {
        String schema = tenant("16");
        UUID visit = consult(schema, patient(schema, "P001"), "Fictional existing consultation.");
        jdbc.update("UPDATE " + schema + ".consultations SET motif = 'Fictional reason' WHERE id = ?", visit);
        String encounters = "SELECT * FROM " + schema + ".consultations ORDER BY id";
        String tenantHistory = "SELECT * FROM " + schema + ".flyway_schema_history_tenant ORDER BY installed_rank";
        String platformHistory = "SELECT * FROM " + platformSchema + ".flyway_schema_history ORDER BY installed_rank";
        var consultations = jdbc.queryForList(encounters);
        var tenantApplied = jdbc.queryForList(tenantHistory);
        var platformApplied = jdbc.queryForList(platformHistory);

        assertEquals(1, tenantFlyway(schema, "17").migrate().migrationsExecuted);

        assertEquals(consultations, jdbc.queryForList(encounters));
        var upgraded = jdbc.queryForList(tenantHistory);
        assertEquals(tenantApplied, upgraded.subList(0, upgraded.size() - 1));
        assertEquals("17", history(schema).getLast());
        assertEquals(platformApplied, jdbc.queryForList(platformHistory));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".prescription_designs", Integer.class));
    }

    @Test
    void prescriptionDesignTableEnforcesIsolationKeyAndLeastPrivilege()
    {
        String first = tenant("latest");
        String second = tenant("latest");
        String table = first + ".prescription_designs";
        String insert = "INSERT INTO " + table + " (doctor_account_id, layout, updated_at)"
            + " VALUES (?, CAST(? AS JSONB), now())";
        UUID doctor = UUID.randomUUID();
        String layout = """
            {"elements":[],"dateSlot":{"y":46,"style":{"font":"sans","size":12,"align":"center","spacing":1}},
             "bodyStyle":{"font":"sans","size":12,"align":"left","spacing":1}}
            """;
        jdbc.update(insert, doctor, layout);
        assertDatabaseError("23505", "prescription_designs_pkey", () -> jdbc.update(insert, doctor, layout));
        assertDatabaseError("23502", null, () -> jdbc.update(insert, null, layout));
        assertDatabaseError("23502", null, () -> jdbc.update(insert, UUID.randomUUID(), null));
        assertDatabaseError("23514", "prescription_designs_layout_object_check",
            () -> jdbc.update(insert, UUID.randomUUID(), "[]"));
        assertDatabaseError("23502", null, () -> jdbc.update("UPDATE " + table + " SET updated_at = NULL"));
        jdbc.update(insert.replace(table, second + ".prescription_designs"), doctor, layout);
        String tablePrivilege = "SELECT pg_catalog.has_table_privilege('docukore_app', ?, ?)";
        for (String operation : List.of("SELECT", "INSERT"))
        {
            assertTrue(jdbc.queryForObject(tablePrivilege, Boolean.class, table, operation));
        }
        for (String operation : List.of("UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER"))
        {
            assertFalse(jdbc.queryForObject(tablePrivilege, Boolean.class, table, operation));
        }
        String columnPrivilege = "SELECT pg_catalog.has_column_privilege('docukore_app', ?, ?, 'UPDATE')";
        assertTrue(jdbc.queryForObject(columnPrivilege, Boolean.class, table, "layout"));
        assertTrue(jdbc.queryForObject(columnPrivilege, Boolean.class, table, "updated_at"));
        assertFalse(jdbc.queryForObject(columnPrivilege, Boolean.class, table, "doctor_account_id"));
    }

    @Test
    void serialMigrationPreservesDesignsAndHistoryWithRestrictedNonCyclingSequence()
    {
        String schema = tenant("17");
        UUID doctor = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".prescription_designs VALUES (?, '{}'::jsonb, now())", doctor);
        var designs = jdbc.queryForList("SELECT * FROM " + schema + ".prescription_designs");
        var applied = history(schema);
        assertEquals(1, tenantFlyway(schema, "18").migrate().migrationsExecuted);
        assertEquals(designs, jdbc.queryForList("SELECT * FROM " + schema + ".prescription_designs"));
        assertEquals(applied, history(schema).subList(0, 17));
        assertEquals("18", history(schema).getLast());
        String sequence = schema + ".prescription_serial_seq";
        assertFalse(jdbc.queryForObject("SELECT seqcycle FROM pg_catalog.pg_sequence WHERE seqrelid = ?::regclass",
            Boolean.class, sequence));
        assertEquals(100000L, jdbc.queryForObject("SELECT nextval(?::regclass)", Long.class, sequence));
        assertTrue(jdbc.queryForObject("SELECT has_sequence_privilege('docukore_app', ?, 'USAGE')",
            Boolean.class, sequence));
        assertFalse(jdbc.queryForObject("SELECT has_sequence_privilege('docukore_app', ?, 'UPDATE')",
            Boolean.class, sequence));
        String jobs = schema + ".prescription_print_jobs";
        String values = schema + ".prescription_print_job_serials";
        UUID job = UUID.randomUUID();
        jdbc.update("INSERT INTO " + jobs + " VALUES (?, ?, 1, now() + interval '24 hours')", doctor, job);
        jdbc.update("INSERT INTO " + values + " VALUES (?, ?, 0, 100000)", doctor, job);
        assertDatabaseError("23505", "prescription_print_job_serials_number_key", () ->
            jdbc.update("INSERT INTO " + values + " VALUES (?, ?, 1, 100000)", doctor, job));
        for (String table : List.of(jobs, values))
        {
            for (String privilege : List.of("SELECT", "INSERT", "DELETE"))
            {
                assertTrue(jdbc.queryForObject("SELECT has_table_privilege('docukore_app', ?, ?)",
                    Boolean.class, table, privilege));
            }
            for (String privilege : List.of("UPDATE", "TRUNCATE", "REFERENCES", "TRIGGER"))
            {
                assertFalse(jdbc.queryForObject("SELECT has_table_privilege('docukore_app', ?, ?)",
                    Boolean.class, table, privilege));
            }
        }
        jdbc.update("DELETE FROM " + jobs);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + values, Integer.class));
    }

    @Test
    void freshTenantConsultationsStoreAnOptionalNoteAndExplicitTimestamps()
    {
        String schema = tenant("latest");
        UUID patientId = patient(schema, "P001");
        UUID id = consult(schema, patientId, null);

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".consultations"
            + " WHERE id = ? AND patient_id = ? AND note IS NULL"
            + " AND consultation_date = TIMESTAMPTZ '2025-01-02 09:00:00+00'"
            + " AND created_at = TIMESTAMPTZ '2025-01-02 10:00:00+00'"
            + " AND updated_at = TIMESTAMPTZ '2025-01-02 11:00:00+00'", Integer.class, id, patientId));
        assertEquals(List.of("consultation_date", "created_at", "updated_at"), jdbc.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = 'consultations'"
                + " AND data_type = 'timestamp with time zone' ORDER BY column_name", String.class, schema));
        assertEquals("text", jdbc.queryForObject(
            "SELECT data_type FROM information_schema.columns WHERE table_schema = ? AND table_name = 'consultations'"
                + " AND column_name = 'note'", String.class, schema));
    }

    @Test
    void consultationForeignKeyRestrictsDeletionAndCannotReferenceAnotherTenant()
    {
        String schema = tenant("latest");
        UUID otherTenantPatient = patient(tenant("latest"), "P001");
        assertDatabaseError("23503", "consultations_patient_fk", () -> consult(schema, otherTenantPatient, null));

        UUID patientId = patient(schema, "P001");
        consult(schema, patientId, null);
        assertDatabaseError("23001", "consultations_patient_fk",
            () -> jdbc.update("DELETE FROM " + schema + ".patients WHERE id = ?", patientId));
    }

    @Test
    void consultationsRequireTheirIdPatientAndTimestamps()
    {
        String schema = tenant("latest");
        UUID patientId = patient(schema, "P001");
        UUID id = consult(schema, patientId, null);

        for (String column : List.of("id", "patient_id", "consultation_date", "created_at", "updated_at"))
        {
            var failure = databaseFailure(() -> jdbc.update(
                "UPDATE " + schema + ".consultations SET " + column + " = NULL WHERE id = ?", id));
            assertEquals("23502", failure.getSQLState(), column);
            assertEquals(column, failure.getServerErrorMessage().getColumn());
        }
    }

    @Test
    void consultationsUseAUuidPrimaryKey()
    {
        String schema = tenant("latest");
        assertEquals(List.of("id"), jdbc.queryForList(
            "SELECT y.column_name FROM information_schema.table_constraints c"
                + " JOIN information_schema.key_column_usage y USING (table_schema, table_name, constraint_name)"
                + " WHERE c.table_schema = ? AND c.table_name = 'consultations' AND c.constraint_type = 'PRIMARY KEY'",
            String.class, schema));
        assertEquals(List.of("id", "patient_id"), jdbc.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = 'consultations'"
                + " AND data_type = 'uuid' ORDER BY column_name", String.class, schema));
    }

    @Test
    void consultationHistoryIndexSortsByPatientThenMostRecentWithIdTieBreaker()
    {
        String schema = tenant("latest");
        String definition = jdbc.queryForObject("SELECT indexdef FROM pg_catalog.pg_indexes"
            + " WHERE schemaname = ? AND tablename = 'consultations' AND indexname = ?",
            String.class, schema, "idx_consultations_patient_history");
        assertTrue(definition.endsWith(" USING btree (patient_id, consultation_date DESC, id DESC)"), definition);
    }

    private UUID consult(String schema, UUID patientId, String note)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".consultations"
            + " (id, patient_id, consultation_date, note, created_at, updated_at)"
            + " VALUES (?, ?, TIMESTAMPTZ '2025-01-02 10:00:00+01', ?,"
            + " TIMESTAMPTZ '2025-01-02 11:00:00+01', TIMESTAMPTZ '2025-01-02 12:00:00+01')", id, patientId, note);
        return id;
    }

    @Test
    void patientNumbersAreUniqueWithinOneCabinetSchemaButReusableInAnother()
    {
        String first = tenant("latest");
        patient(first, "P001");
        assertDatabaseError("23505", "unique_patient_number", () -> patient(first, "P001"));
        patient(tenant("latest"), "P001");
    }

    @ParameterizedTest(name = "active phone rejects invalid normalized input [{index}]")
    @NullAndEmptySource
    @ValueSource(strings = {
        "98765432", "+0123456789", "+216 98765432",
        "+1234567890123456", "+1", "+21698765432\n", "+٢١٦٩٨٧٦٥٤٣٢"
    })
    void activePhonesRequireE164Shape(String normalized)
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001");
        assertDatabaseError("23514", "patient_contacts_active_phone_e164",
            () -> contact(schema, id, "PHONE", normalized, true));
        assertDatabaseError("23514", "patient_contacts_active_phone_e164",
            () -> contact(schema, id, "MOBILE", normalized, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PHONE", "MOBILE", "EMAIL"})
    void lifecycleCannotBeNullEvenForNonPhoneContacts(String type)
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001");
        assertDatabaseError("23502", null, () -> contact(schema, id, type, null, null));
    }

    @Test
    void invalidInactivePhoneCannotBeActivatedAndActiveNormalizationCannotBeCleared()
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001");
        UUID inactive = contact(schema, id, "PHONE", null, false);
        assertDatabaseError("23514", "patient_contacts_active_phone_e164",
            () -> jdbc.update(
                "UPDATE " + schema + ".patient_contacts SET is_current = true WHERE id = ?",
                inactive));
        UUID active = contact(schema, id, "MOBILE", PHONE, true);
        assertDatabaseError("23514", "patient_contacts_active_phone_e164",
            () -> jdbc.update(
                "UPDATE " + schema + ".patient_contacts SET value_normalized = NULL WHERE id = ?",
                active));
    }

    @Test
    void inactiveUnnormalizedContactsAndPatientsWithoutPhonesRemainRepresentable()
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001");
        UUID noPhone = patient(schema, "P002");
        contact(schema, id, "PHONE", null, false);
        contact(schema, id, "EMAIL", null, true);
        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patient_contacts WHERE patient_id = ?",
            Integer.class, noPhone));
    }

    @Test
    void phoneUniqueAcrossPatientsAndTypesIncludingSamePatientDuplicateRows()
    {
        String schema = tenant("latest");
        UUID first = patient(schema, "P001");
        UUID second = patient(schema, "P002");
        contact(schema, first, "PHONE", PHONE, true);
        assertDatabaseError("23505", "idx_patient_contacts_unique_normalized_phone",
            () -> contact(schema, second, "MOBILE", PHONE, true));
        assertDatabaseError("23505", "idx_patient_contacts_unique_normalized_phone",
            () -> contact(schema, first, "MOBILE", PHONE, true));
        assertEquals(2, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patients", Integer.class));
    }

    @Test
    void differentNumbersAndIndependentSchemasAreAllowedAndOriginalIsPreserved()
    {
        String first = tenant("latest");
        String second = tenant("latest");
        UUID id = patient(first, "P001");
        UUID original = contact(first, id, "PHONE", PHONE, true);
        contact(first, id, "MOBILE", "+33123456789", true);
        contact(second, patient(second, "P001"), "PHONE", PHONE, true);
        assertEquals("original fictional input", jdbc.queryForObject(
            "SELECT value FROM " + first + ".patient_contacts WHERE id = ?",
            String.class, original));
        assertEquals(2, jdbc.queryForObject(
            "SELECT count(*) FROM " + first + ".patient_contacts", Integer.class));
    }

    @Test
    void deactivationAllowsReuseButReactivationOfOldAssignmentIsRejected()
    {
        String schema = tenant("latest");
        UUID original = contact(schema, patient(schema, "P001"), "PHONE", PHONE, true);
        jdbc.update("UPDATE " + schema + ".patient_contacts SET is_current = false WHERE id = ?", original);
        contact(schema, patient(schema, "P002"), "PHONE", PHONE, true);
        assertDatabaseError("23505", "idx_patient_contacts_unique_normalized_phone",
            () -> jdbc.update("UPDATE " + schema + ".patient_contacts SET is_current = true WHERE id = ?", original));
        assertEquals(2, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patient_contacts", Integer.class));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
        "2000,2,29,COMPLETE_DATE", "2024,2,29,COMPLETE_DATE", "1899,12,31,COMPLETE_DATE",
        "2400,2,29,COMPLETE_DATE", "2024,2,NULL,YEAR_MONTH", "1800,NULL,NULL,YEAR_ONLY", "NULL,NULL,NULL,UNKNOWN"
    })
    void validCalendarAndPartialDatesPreservePrecision(Integer year, Integer month, Integer day, String precision)
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001", year, month, day, precision);
        assertEquals(day, jdbc.queryForObject(
            "SELECT birth_day FROM " + schema + ".patients WHERE id = ?",
            Integer.class, id));
        assertEquals(precision, jdbc.queryForObject(
            "SELECT birth_precision FROM " + schema + ".patients WHERE id = ?",
            String.class, id));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
        "2023,2,29,COMPLETE_DATE", "1900,2,29,COMPLETE_DATE", "2100,2,29,COMPLETE_DATE",
        "2024,2,31,COMPLETE_DATE", "2024,4,31,COMPLETE_DATE", "2024,13,1,COMPLETE_DATE",
        "2024,1,0,COMPLETE_DATE", "2024,1,NULL,COMPLETE_DATE", "NULL,1,1,COMPLETE_DATE",
        "2024,13,NULL,YEAR_MONTH", "2024,1,1,YEAR_MONTH", "2024,NULL,NULL,YEAR_MONTH",
        "2024,1,NULL,YEAR_ONLY", "NULL,NULL,NULL,YEAR_ONLY", "2024,NULL,NULL,UNKNOWN", "0,NULL,NULL,YEAR_ONLY"
    })
    void invalidCalendarOrPrecisionIsRejected(Integer year, Integer month, Integer day, String precision)
    {
        String schema = tenant("latest");
        assertDatabaseError("23514", "valid_birth_date", () -> patient(schema, "P001", year, month, day, precision));
    }

    private void allergy(String schema, UUID id)
    {
        jdbc.update("INSERT INTO " + schema + ".patient_allergies " +
            "(id, patient_id, allergen_type, allergen_name, reaction_severity, created_at) " +
            "VALUES (?, ?, 'DRUG', 'Fictional allergen', 'UNKNOWN', now())", UUID.randomUUID(), id);
    }

    @Test
    void unknownAllergySeverityIsNotNoKnownAllergiesAndDeletionIsRestricted()
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001");
        allergy(schema, id);
        assertDatabaseError("23001", "patient_allergies_patient_id_fkey",
            () -> jdbc.update(
                "DELETE FROM " + schema + ".patients WHERE id = ?", id));
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patient_allergies WHERE reaction_severity = 'UNKNOWN'",
            Integer.class));
    }

    @Test
    void medicalAlertPreventsPatientDeletion()
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001");
        jdbc.update(
            "INSERT INTO " + schema + ".patient_medical_alerts "
                + "(id, patient_id, alert_type, alert_description, severity, effective_from, created_at, created_by) "
                + "VALUES (?, ?, 'PRECAUTION', 'Fictional alert', 'WARNING', now(), now(), ?)",
            UUID.randomUUID(), id, UUID.randomUUID());
        assertDatabaseError("23001", "patient_medical_alerts_patient_id_fkey",
            () -> jdbc.update(
                "DELETE FROM " + schema + ".patients WHERE id = ?", id));
    }

    @Test
    void archivalPreservesPatientAndMedicalSafetyRecordsWithoutReleasingPhone()
    {
        String schema = tenant("latest");
        UUID id = patient(schema, "P001");
        allergy(schema, id);
        contact(schema, id, "PHONE", PHONE, true);
        jdbc.update("UPDATE " + schema + ".patients SET archived_at = now(), updated_at = now() WHERE id = ?", id);
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patients WHERE archived_at IS NOT NULL",
            Integer.class));
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patient_allergies", Integer.class));
        UUID second = patient(schema, "P002");
        assertDatabaseError("23505", "idx_patient_contacts_unique_normalized_phone",
            () -> contact(schema, second, "PHONE", PHONE, true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void v6DuplicateDiagnosticsContainCountsOnlyIncludingSamePatientRows(boolean samePatient) throws Exception
    {
        String schema = tenant("5");
        UUID first = patient(schema, "P001");
        UUID second = samePatient ? first : patient(schema, "P002");
        contact(schema, first, "PHONE", PHONE, true);
        contact(schema, second, "MOBILE", PHONE, true);
        String migration = new String(
            getClass().getResourceAsStream(
                "/db/migration/tenant/V6__enforce_unique_patient_phone_numbers.sql").readAllBytes(),
            java.nio.charset.StandardCharsets.UTF_8);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement())
        {
            statement.execute("SET search_path TO " + schema);
            java.sql.SQLException error = assertThrows(java.sql.SQLException.class, () -> statement.execute(migration));
            assertEquals("P0001", error.getSQLState());
            assertFalse(error.getMessage().contains(PHONE),
                "Migration exception must not contain contact values");
            StringBuilder notices = new StringBuilder();
            for (java.sql.SQLWarning warning = statement.getWarnings(); warning != null;
                    warning = warning.getNextWarning())
            {
                notices.append(warning.getMessage());
            }
            assertFalse(notices.toString().contains(PHONE), "Migration notices must contain counts only");
            assertTrue(notices.toString().contains("duplicate_groups=1, duplicate_rows=2"));
        }
        assertEquals(5, history(schema).size());
    }

    @Test
    void upgradingFromV6PreservesExistingRowsAndOriginalInput()
    {
        String schema = tenant("6");
        UUID id = patient(schema, "P001");
        contact(schema, id, "PHONE", PHONE, true);
        assertEquals(List.of("1", "2", "3", "4", "5", "6"), history(schema));
        tenantFlyway(schema, "19").migrate();
        assertEquals(19, history(schema).size());
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patients WHERE id = ?",
            Integer.class, id));
        assertEquals("original fictional input", jdbc.queryForObject(
            "SELECT value FROM " + schema + ".patient_contacts",
            String.class));
    }

    @Test
    void patientCreationUpgradePreservesRowsAndStartsNumbersAfterExistingPatientNumbers()
    {
        String schema = tenant("8");
        UUID id = patient(schema, "PAT-000042");
        patient(schema, "legacy-number");
        List<String> originalHistory = history(schema);
        tenantFlyway(schema, "19").migrate();
        assertEquals(originalHistory, history(schema).subList(0, 8));
        assertEquals("19", history(schema).getLast());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".patients", Integer.class));
        assertEquals("PAT-000042", jdbc.queryForObject(
            "SELECT patient_number FROM " + schema + ".patients WHERE id = ?", String.class, id));
        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patients WHERE initial_note IS NOT NULL", Integer.class));
        assertEquals(43L, jdbc.queryForObject(
            "SELECT nextval('" + schema + ".patient_number_seq')", Long.class));
        assertEquals(44L, jdbc.queryForObject(
            "SELECT nextval('" + schema + ".patient_number_seq')", Long.class));
        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patient_contacts", Integer.class));
    }

    @Test
    void patientPhoneUpdateUpgradePreservesExistingPatientsContactsAndAppliedHistory()
    {
        String schema = tenant("9");
        UUID id = patient(schema, "PATCH-LEGACY", 1988, 2, null, "YEAR_MONTH");
        contact(schema, id, "PHONE", PHONE, true);
        contact(schema, id, "MOBILE", "+21620999888", false);
        contact(schema, id, "EMAIL", null, true);
        jdbc.update("UPDATE " + schema + ".patients SET initial_note = ? WHERE id = ?",
            "  Fictional persisted legacy note.  ", id);
        var patients = jdbc.queryForList("SELECT * FROM " + schema + ".patients ORDER BY id");
        var contacts = jdbc.queryForList("SELECT * FROM " + schema + ".patient_contacts ORDER BY id");
        var applied = jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant ORDER BY installed_rank");

        assertEquals(1, tenantFlyway(schema, "10").migrate().migrationsExecuted);

        assertEquals(patients, jdbc.queryForList("SELECT * FROM " + schema + ".patients ORDER BY id"));
        assertEquals(contacts, jdbc.queryForList("SELECT * FROM " + schema + ".patient_contacts ORDER BY id"));
        assertEquals(applied, jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant WHERE version::integer <= 9 ORDER BY installed_rank"));
        assertEquals("10", history(schema).getLast());
    }

    @Test
    void consultationUpgradePreservesV10PatientsContactsAndAppliedHistory()
    {
        String schema = tenant("10");
        UUID patientId = patient(schema, "PAT-000042", 1988, 2, null, "YEAR_MONTH");
        contact(schema, patientId, "PHONE", PHONE, true);
        jdbc.update("UPDATE " + schema + ".patients SET initial_note = ? WHERE id = ?",
            "Fictional pre-consultation note.", patientId);
        var patients = jdbc.queryForList("SELECT * FROM " + schema + ".patients ORDER BY id");
        var contacts = jdbc.queryForList("SELECT * FROM " + schema + ".patient_contacts ORDER BY id");
        var applied = jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant ORDER BY installed_rank");

        assertEquals(1, tenantFlyway(schema, "11").migrate().migrationsExecuted);

        assertEquals(patients, jdbc.queryForList("SELECT * FROM " + schema + ".patients ORDER BY id"));
        assertEquals(contacts, jdbc.queryForList("SELECT * FROM " + schema + ".patient_contacts ORDER BY id"));
        assertEquals(applied, jdbc.queryForList("SELECT * FROM " + schema
            + ".flyway_schema_history_tenant WHERE version::integer <= 10 ORDER BY installed_rank"));
        assertEquals("11", history(schema).getLast());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".consultations", Integer.class));
        UUID id = consult(schema, patientId, "Fictional consultation note.");
        assertEquals("Fictional consultation note.", jdbc.queryForObject("SELECT note FROM " + schema
            + ".consultations WHERE id = ? AND patient_id = ?", String.class, id, patientId));
    }

    @Test
    void consultationEditUpgradePreservesV11ConsultationsAndAppliedHistory()
    {
        String schema = tenant("11");
        String consultations = schema + ".consultations";
        String migrationHistory = schema + ".flyway_schema_history_tenant";
        UUID patientId = patient(schema, "P001");
        consult(schema, patientId, "Fictional persisted consultation note.");
        consult(schema, patientId, null);
        var rows = jdbc.queryForList("SELECT * FROM " + consultations + " ORDER BY id");
        var applied = jdbc.queryForList("SELECT * FROM " + migrationHistory + " ORDER BY installed_rank");
        String updatePrivilege = "SELECT pg_catalog.has_any_column_privilege('docukore_app', ?, 'UPDATE')";
        assertFalse(jdbc.queryForObject(updatePrivilege, Boolean.class, consultations));

        assertEquals(1, tenantFlyway(schema, "12").migrate().migrationsExecuted);

        assertEquals(rows, jdbc.queryForList("SELECT * FROM " + consultations + " ORDER BY id"));
        assertEquals(applied, jdbc.queryForList("SELECT * FROM " + migrationHistory
            + " WHERE version::integer <= 11 ORDER BY installed_rank"));
        assertEquals("12", history(schema).getLast());
        assertTrue(jdbc.queryForObject(updatePrivilege, Boolean.class, consultations));
    }

    @Test
    void structuredConsultationUpgradePreservesLegacyRowsAndAppliedHistory()
    {
        String schema = tenant("15");
        String table = schema + ".consultations";
        UUID patientId = patient(schema, "P001");
        UUID noted = consult(schema, patientId, "Fictional note.\nSecond line.");
        consult(schema, patientId, null);
        String originalColumns = "SELECT id, patient_id, consultation_date, note, created_at, updated_at FROM ";
        var rows = jdbc.queryForList(originalColumns + table + " ORDER BY id");
        String historyQuery = "SELECT * FROM " + schema
            + ".flyway_schema_history_tenant WHERE version::integer <= 15 ORDER BY installed_rank";
        var applied = jdbc.queryForList(historyQuery);

        assertEquals(1, tenantFlyway(schema, "16").migrate().migrationsExecuted);

        assertEquals(rows, jdbc.queryForList(originalColumns + table + " ORDER BY id"));
        assertEquals(applied, jdbc.queryForList(historyQuery));
        assertEquals("16", history(schema).getLast());
        List<String> fields = List.of("motif", "symptoms", "medical_observations", "clinical_examination",
            "blood_pressure", "heart_rate", "temperature_c", "weight_kg", "diagnosis", "treatment",
            "recommendations", "follow_up");
        for (String field : fields)
        {
            assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + field + " IS NULL",
                Integer.class));
            assertTrue(jdbc.queryForObject(
                "SELECT pg_catalog.has_column_privilege('docukore_app', ?, ?, 'UPDATE')", Boolean.class, table, field));
        }
        for (String field : List.of("id", "patient_id", "created_at"))
        {
            assertFalse(jdbc.queryForObject(
                "SELECT pg_catalog.has_column_privilege('docukore_app', ?, ?, 'UPDATE')", Boolean.class, table, field));
        }
        assertDatabaseError("23514", "consultations_heart_rate_check",
            () -> jdbc.update("UPDATE " + table + " SET heart_rate = 0 WHERE id = ?", noted));
        assertDatabaseError("23514", "consultations_temperature_c_check",
            () -> jdbc.update("UPDATE " + table + " SET temperature_c = 'NaN' WHERE id = ?", noted));
        assertDatabaseError("23514", "consultations_weight_kg_check",
            () -> jdbc.update("UPDATE " + table + " SET weight_kg = -1 WHERE id = ?", noted));
    }

    @Test
    void allergyUpgradeBackfillsV12RowsWithoutChangingExistingClinicalDataOrHistory()
    {
        String schema = tenant("12");
        UUID patientId = patient(schema, "P001");
        consult(schema, patientId, "Fictional consultation before allergy update.");

        String allergies = schema + ".patient_allergies";
        String alerts = schema + ".patient_medical_alerts";
        String insertAllergy = "INSERT INTO " + allergies
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, is_active, created_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional allergen', 'UNKNOWN', false, TIMESTAMPTZ '2025-01-03 11:00:00+01')";
        UUID allergyId = UUID.randomUUID();
        jdbc.update(insertAllergy, allergyId, patientId);
        jdbc.update("INSERT INTO " + alerts
            + " (id, patient_id, alert_type, alert_description, severity, effective_from, created_at, created_by)"
            + " VALUES (?, ?, 'PRECAUTION', 'Fictional medical alert', 'WARNING',"
            + " TIMESTAMPTZ '2025-01-05 10:00:00+00', TIMESTAMPTZ '2025-01-04 23:00:00+00', ?)",
            UUID.randomUUID(), patientId, UUID.randomUUID());

        String patientRows = "SELECT * FROM " + schema + ".patients ORDER BY id";
        String consultationRows = "SELECT * FROM " + schema + ".consultations ORDER BY id";
        String alertRows = "SELECT * FROM " + alerts + " ORDER BY id";
        String allergyRowsWithoutUpdatedAt = "SELECT (to_jsonb(a) - 'updated_at')::text FROM " + allergies
            + " a ORDER BY id";
        String migrationHistory = schema + ".flyway_schema_history_tenant";
        var patients = jdbc.queryForList(patientRows);
        var consultations = jdbc.queryForList(consultationRows);
        var medicalAlerts = jdbc.queryForList(alertRows);
        var originalAllergies = jdbc.queryForList(allergyRowsWithoutUpdatedAt, String.class);
        var applied = jdbc.queryForList("SELECT * FROM " + migrationHistory + " ORDER BY installed_rank");

        assertEquals(1, tenantFlyway(schema, "13").migrate().migrationsExecuted);

        assertEquals(patients, jdbc.queryForList(patientRows));
        assertEquals(consultations, jdbc.queryForList(consultationRows));
        assertEquals(medicalAlerts, jdbc.queryForList(alertRows));
        assertEquals(originalAllergies, jdbc.queryForList(allergyRowsWithoutUpdatedAt, String.class));
        assertEquals(applied, jdbc.queryForList("SELECT * FROM " + migrationHistory
            + " WHERE version::integer <= 12 ORDER BY installed_rank"));
        assertEquals("13", history(schema).getLast());

        assertAllergyUpdateTimestamp(schema, allergies, allergyId);
        assertEquals(Boolean.TRUE, jdbc.queryForObject(insertAllergy + " RETURNING updated_at = CURRENT_TIMESTAMP",
            Boolean.class, UUID.randomUUID(), patientId));
    }

    @Test
    void deletionUpgradePreservesV13DataAndHistoryAndFingerprintsEveryPatientOwnedTable()
    {
        String schema = tenant("13");
        UUID patientId = patient(schema, "P001");
        UUID otherPatient = patient(schema, "P002");
        seedDeletionImpactRows(schema, patientId);
        String migrationHistory = schema + ".flyway_schema_history_tenant";
        var applied = jdbc.queryForList("SELECT * FROM " + migrationHistory + " ORDER BY installed_rank");
        Map<String, String> changes = Map.ofEntries(
            Map.entry("patients", "initial_note = ''"),
            Map.entry("patient_names", "notes = 'Fictional revised former name note'"),
            Map.entry("patient_identifiers", "validation_status = 'VERIFIED'"),
            Map.entry("patient_administrative_identity", "pronouns = 'Fictional pronouns'"),
            Map.entry("patient_contacts", "value = 'Fictional revised original number'"),
            Map.entry("patient_addresses", "street_address_line_2 = 'Fictional revised address'"),
            Map.entry("patient_emergency_contacts", "notes = 'Fictional revised contact note'"),
            Map.entry("consultations", "note = 'Fictional revised consultation'"),
            Map.entry("patient_allergies", "notes = 'Fictional revised allergy note'"),
            Map.entry("patient_conditions", "note = 'Fictional revised condition note'"),
            Map.entry("patient_medical_alerts", "severity = 'CRITICAL'"));
        var originalRows = changes.keySet().stream()
            .collect(java.util.stream.Collectors.toMap(name -> name,
                name -> jdbc.queryForList("SELECT * FROM " + schema + "." + name + " ORDER BY id")));

        assertEquals(1, tenantFlyway(schema, "14").migrate().migrationsExecuted);
        assertEquals(applied, jdbc.queryForList("SELECT * FROM " + migrationHistory
            + " WHERE version::integer <= 13 ORDER BY installed_rank"));
        assertEquals("14", history(schema).getLast());
        originalRows.forEach((name, rows) -> assertEquals(rows,
            jdbc.queryForList("SELECT * FROM " + schema + "." + name + " ORDER BY id"), name));

        String impact = "SELECT * FROM " + schema + ".patient_deletion_impact(?, ?)";
        assertTrue(jdbc.queryForList(impact, CABINET, UUID.randomUUID()).isEmpty());
        assertTrue(jdbc.queryForList(impact, UUID.randomUUID(), patientId).isEmpty());
        assertImpactCounts(jdbc.queryForMap(impact, CABINET, otherPatient), 0L, 0L, 0L, 0L);
        assertImpactCounts(jdbc.queryForMap(impact, CABINET, patientId), 2L, 1L, 1L, 1L);
        byte[] fingerprint = impactFingerprint(impact, patientId);
        assertEquals(32, fingerprint.length);
        transactions.executeWithoutResult(status ->
        {
            jdbc.execute("SET LOCAL TIME ZONE 'Pacific/Auckland'");
            jdbc.execute("SET LOCAL DateStyle TO 'ISO, DMY'");
            assertArrayEquals(fingerprint, impactFingerprint(impact, patientId));
        });
        jdbc.update("UPDATE " + schema + ".patients SET initial_note = 'Unrelated fictional note' WHERE id = ?",
            otherPatient);
        assertArrayEquals(fingerprint, impactFingerprint(impact, patientId));
        for (var change : changes.entrySet())
        {
            String name = change.getKey();
            byte[] before = impactFingerprint(impact, patientId);
            String key = "patients".equals(name) ? "id" : "patient_id";
            assertEquals("consultations".equals(name) ? 2 : 1, jdbc.update(
                "UPDATE " + schema + "." + name + " SET " + change.getValue() + " WHERE " + key + " = ?", patientId));
            assertFalse(Arrays.equals(before, impactFingerprint(impact, patientId)), name);
            assertImpactCounts(jdbc.queryForMap(impact, CABINET, patientId), 2L, 1L, 1L, 1L);
        }
    }

    private void seedDeletionImpactRows(String schema, UUID patientId)
    {
        consult(schema, patientId, "Fictional first consultation");
        consult(schema, patientId, "Fictional second consultation");
        contact(schema, patientId, "PHONE", PHONE, false);
        jdbc.update("INSERT INTO " + schema + ".patient_names"
            + " (id, patient_id, name_type, given_name, family_name, is_current, created_at)"
            + " VALUES (?, ?, 'FORMER', 'Fictional', 'Former', false, now())", UUID.randomUUID(), patientId);
        jdbc.update("INSERT INTO " + schema + ".patient_identifiers"
            + " (id, patient_id, identifier_type, identifier_value, created_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional identifier', now())", UUID.randomUUID(), patientId);
        jdbc.update("INSERT INTO " + schema + ".patient_administrative_identity (id, patient_id, updated_at)"
            + " VALUES (?, ?, now())", UUID.randomUUID(), patientId);
        jdbc.update("INSERT INTO " + schema + ".patient_addresses"
            + " (id, patient_id, address_type, street_address_line_1, city, is_current, created_at)"
            + " VALUES (?, ?, 'RESIDENTIAL', 'Fictional address', 'Fictional city', false, now())",
            UUID.randomUUID(), patientId);
        jdbc.update("INSERT INTO " + schema + ".patient_emergency_contacts"
            + " (id, patient_id, relationship, full_name, created_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional emergency contact', now())", UUID.randomUUID(), patientId);
        jdbc.update("INSERT INTO " + schema + ".patient_allergies"
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, is_active, created_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional allergen', 'UNKNOWN', false, now())", UUID.randomUUID(), patientId);
        jdbc.update("INSERT INTO " + schema + ".patient_conditions"
            + " (id, patient_id, condition_name, is_active, created_at, created_by)"
            + " VALUES (?, ?, 'Fictional condition', false, now(), ?)",
            UUID.randomUUID(), patientId, UUID.randomUUID());
        jdbc.update("INSERT INTO " + schema + ".patient_medical_alerts"
            + " (id, patient_id, alert_type, alert_description, severity, is_active, effective_from, created_at,"
            + " created_by) VALUES (?, ?, 'PRECAUTION', 'Fictional alert', 'WARNING', false, now(), now(), ?)",
            UUID.randomUUID(), patientId, UUID.randomUUID());
    }

    private static void assertImpactCounts(Map<String, Object> impact, long consultations, long allergies,
        long conditions, long medicalAlerts)
    {
        assertEquals(consultations, impact.get("consultations"));
        assertEquals(allergies, impact.get("allergies"));
        assertEquals(conditions, impact.get("conditions"));
        assertEquals(medicalAlerts, impact.get("medical_alerts"));
    }

    private byte[] impactFingerprint(String query, UUID patientId)
    {
        return (byte[]) jdbc.queryForMap(query, CABINET, patientId).get("fingerprint");
    }

    private void assertAllergyUpdateTimestamp(String schema, String allergies, UUID id)
    {
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
            "SELECT updated_at = created_at FROM " + allergies + " WHERE id = ?", Boolean.class, id));
        assertEquals("timestamp with time zone", jdbc.queryForObject(
            "SELECT data_type FROM information_schema.columns WHERE table_schema = ?"
                + " AND table_name = 'patient_allergies' AND column_name = 'updated_at'", String.class, schema));
        var failure = databaseFailure(() -> jdbc.update("UPDATE " + allergies + " SET updated_at = NULL WHERE id = ?",
            id));
        assertEquals("23502", failure.getSQLState());
        assertEquals("updated_at", failure.getServerErrorMessage().getColumn());
    }

    @Test
    void patientConditionsPersistWithAnOptionalNoteAndActiveAndTimestampDefaults()
    {
        String schema = tenant("latest");
        String conditions = schema + ".patient_conditions";
        UUID patientId = patient(schema, "P001");
        UUID conditionId = UUID.randomUUID();
        UUID creatorId = UUID.randomUUID();
        String name = "C".repeat(255);

        assertEquals(Boolean.TRUE, jdbc.queryForObject(insertCondition(conditions)
            + " RETURNING is_active AND updated_at = CURRENT_TIMESTAMP AND note IS NULL",
            Boolean.class, conditionId, patientId, name, creatorId));

        String note = "N".repeat(500);
        assertEquals(1, jdbc.update("UPDATE " + conditions + " SET note = ?, is_active = false WHERE id = ?",
            note, conditionId));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + conditions
            + " WHERE id = ? AND patient_id = ? AND condition_name = ? AND note = ? AND is_active = false"
            + " AND created_at = TIMESTAMPTZ '2025-01-02 10:00:00+00' AND created_by = ?",
            Integer.class, conditionId, patientId, name, note, creatorId));
        assertEquals(List.of("created_at", "updated_at"), jdbc.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = ?"
                + " AND table_name = 'patient_conditions' AND data_type = 'timestamp with time zone'"
                + " ORDER BY column_name", String.class, schema));
        assertEquals(List.of("created_by", "id", "patient_id"), jdbc.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = ?"
                + " AND table_name = 'patient_conditions' AND data_type = 'uuid' ORDER BY column_name",
            String.class, schema));
        assertEquals(List.of("id"), jdbc.queryForList(
            "SELECT y.column_name FROM information_schema.table_constraints c"
                + " JOIN information_schema.key_column_usage y USING (table_schema, table_name, constraint_name)"
                + " WHERE c.table_schema = ? AND c.table_name = 'patient_conditions'"
                + " AND c.constraint_type = 'PRIMARY KEY'", String.class, schema));
        assertTrue(jdbc.queryForList("SELECT indexdef FROM pg_catalog.pg_indexes"
            + " WHERE schemaname = ? AND tablename = 'patient_conditions'", String.class, schema)
            .stream().anyMatch(definition -> definition.endsWith(" USING btree (patient_id)")));
    }

    @Test
    void patientConditionConstraintsProtectRequiredFieldsAndPatientOwnership()
    {
        String schema = tenant("latest");
        String conditions = schema + ".patient_conditions";
        String insert = insertCondition(conditions);
        UUID patientId = patient(schema, "P001");
        UUID otherTenantPatient = patient(tenant("latest"), "P001");
        UUID conditionId = UUID.randomUUID();
        UUID creatorId = UUID.randomUUID();
        jdbc.update(insert, conditionId, patientId, "Fictional condition", creatorId);

        assertEquals("23505", databaseFailure(() -> jdbc.update(
            insert, conditionId, patientId, "Duplicate condition ID", creatorId)).getSQLState());
        assertEquals("23503", databaseFailure(() -> jdbc.update(
            insert, UUID.randomUUID(), otherTenantPatient, "Fictional condition", creatorId)).getSQLState());
        assertEquals("23001", databaseFailure(() -> jdbc.update(
            "DELETE FROM " + schema + ".patients WHERE id = ?", patientId)).getSQLState());
        assertEquals("22001", databaseFailure(() -> jdbc.update(
            "UPDATE " + conditions + " SET condition_name = ? WHERE id = ?", "C".repeat(256), conditionId))
            .getSQLState());
        assertEquals("22001", databaseFailure(() -> jdbc.update(
            "UPDATE " + conditions + " SET note = ? WHERE id = ?", "N".repeat(501), conditionId)).getSQLState());
        for (String column : List.of("id", "patient_id", "condition_name", "is_active", "created_at", "updated_at",
            "created_by"))
        {
            var failure = databaseFailure(() -> jdbc.update(
                "UPDATE " + conditions + " SET " + column + " = NULL WHERE id = ?", conditionId));
            assertEquals("23502", failure.getSQLState(), column);
            assertEquals(column, failure.getServerErrorMessage().getColumn());
        }
    }

    private String insertCondition(String conditions)
    {
        return "INSERT INTO " + conditions + " (id, patient_id, condition_name, created_at, created_by)"
            + " VALUES (?, ?, ?, TIMESTAMPTZ '2025-01-02 11:00:00+01', ?)";
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "null_lifecycle", "null_phone", "malformed_phone",
        "invalid_birth", "same_patient_duplicate"
    })
    void ambiguousUpgradeFailsWithoutRewritingRows(String scenario)
    {
        String schema = tenant("6");
        UUID id = patient(schema, "P001");
        switch (scenario)
        {
            case "null_lifecycle" -> contact(schema, id, "EMAIL", null, null);
            case "null_phone" -> contact(schema, id, "PHONE", null, true);
            case "malformed_phone" -> contact(schema, id, "PHONE", "unresolved", true);
            case "invalid_birth" -> jdbc.update(
                "UPDATE " + schema + ".patients "
                    + "SET birth_year=2023, birth_month=2, birth_day=31, "
                    + "birth_precision='COMPLETE_DATE' WHERE id=?",
                id);
            case "same_patient_duplicate" ->
            {
                // Simulate index drift without editing any migration; duplicate preflight must still catch both rows.
                jdbc.execute("DROP INDEX " + schema + ".idx_patient_contacts_unique_normalized_phone");
                contact(schema, id, "PHONE", PHONE, true);
                contact(schema, id, "MOBILE", PHONE, true);
            }
            default -> throw new IllegalArgumentException("Unknown fixture");
        }
        Integer contacts = jdbc.queryForObject("SELECT count(*) FROM " + schema + ".patient_contacts", Integer.class);
        FlywayException failure = assertThrows(FlywayException.class, () -> tenantFlyway(schema, "latest").migrate());
        Throwable cause = failure;
        while (cause.getCause() != null)
        {
            cause = cause.getCause();
        }
        assertInstanceOf(java.sql.SQLException.class, cause);
        assertEquals("P0001", ((java.sql.SQLException) cause).getSQLState());
        String counts = switch (scenario)
        {
            case "null_lifecycle" -> "null_lifecycle=1, missing_phone=0, malformed_phone=0,"
                + " duplicate_groups=0, duplicate_rows=0, invalid_birth=0";
            case "null_phone" -> "null_lifecycle=0, missing_phone=1, malformed_phone=0,"
                + " duplicate_groups=0, duplicate_rows=0, invalid_birth=0";
            case "malformed_phone" -> "null_lifecycle=0, missing_phone=0, malformed_phone=1,"
                + " duplicate_groups=0, duplicate_rows=0, invalid_birth=0";
            case "invalid_birth" -> "null_lifecycle=0, missing_phone=0, malformed_phone=0,"
                + " duplicate_groups=0, duplicate_rows=0, invalid_birth=1";
            case "same_patient_duplicate" -> "null_lifecycle=0, missing_phone=0, malformed_phone=0,"
                + " duplicate_groups=1, duplicate_rows=2, invalid_birth=0";
            default -> throw new IllegalArgumentException("Unknown fixture");
        };
        assertTrue(cause.getMessage().contains(counts), "Preflight must report counts for the exact index predicate");
        assertFalse(failure.getMessage().contains(PHONE), "Migration error must not contain contact data");
        assertEquals(6, history(schema).size());
        assertEquals(contacts, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patient_contacts", Integer.class));
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM " + schema + ".patients WHERE id=?",
            Integer.class, id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong_key", "wrong_predicate"})
    void upgradeRejectsPhoneIndexWhoseDefinitionNoLongerProtectsCabinetUniqueness(String scenario)
    {
        String schema = tenant("6");
        jdbc.execute("DROP INDEX " + schema + ".idx_patient_contacts_unique_normalized_phone");
        String keys = scenario.equals("wrong_key") ? "patient_id, value_normalized" : "value_normalized";
        String types = scenario.equals("wrong_predicate") ? "'PHONE'" : "'PHONE', 'MOBILE'";
        jdbc.execute("CREATE UNIQUE INDEX idx_patient_contacts_unique_normalized_phone ON "
            + schema + ".patient_contacts (" + keys + ") WHERE contact_type IN ("
            + types + ") AND is_current = true AND value_normalized IS NOT NULL");

        FlywayException failure = assertThrows(FlywayException.class, () -> tenantFlyway(schema, "latest").migrate());
        Throwable cause = failure;
        while (cause.getCause() != null)
        {
            cause = cause.getCause();
        }
        assertInstanceOf(java.sql.SQLException.class, cause);
        assertEquals("P0001", ((java.sql.SQLException) cause).getSQLState());
        assertTrue(cause.getMessage().contains("required phone uniqueness index definition differs"));
        assertEquals(6, history(schema).size());
    }

    @Test
    void snapshotForeignKeyProtectsSourceMetadata()
    {
        String schema = tenant("latest");
        UUID batch = UUID.randomUUID();
        jdbc.update("INSERT INTO " + schema + ".import_batches "
            + "(id, cabinet_id, source_system_id, batch_label, import_type, started_at, initiated_by) "
            + "VALUES (?, ?, ?, 'Fictional batch', 'PATIENT_IDENTITY', now(), ?)",
            batch, CABINET, UUID.randomUUID(), UUID.randomUUID());
        jdbc.update("INSERT INTO " + schema + ".import_source_snapshots "
            + "(id, batch_id, file_name, file_size_bytes, file_hash, encryption_key_id, "
            + "storage_location, created_at) "
            + "VALUES (?, ?, 'fictional.csv', 1, 'fictional-hash', 'not-real-encryption', "
            + "'fictional-location', now())",
            UUID.randomUUID(), batch);
        assertDatabaseError("23001", "import_source_snapshots_batch_id_fkey",
            () -> jdbc.update("DELETE FROM " + schema + ".import_batches WHERE id=?", batch));
    }

    @Test
    void transactionScopedSchemaSelectionDoesNotLeakOnPhysicalConnectionReuse() throws Exception
    {
        String first = tenant("latest");
        String second = tenant("latest");
        patient(first, "FIRST");
        patient(second, "SECOND");
        int backend;
        try (Connection connection = dataSource.getConnection())
        {
            backend = backend(connection);
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement())
            {
                statement.execute("SET LOCAL search_path TO " + first);
                try (ResultSet rows = statement.executeQuery("SELECT patient_number FROM patients"))
                {
                    assertTrue(rows.next());
                    assertEquals("FIRST", rows.getString(1));
                }
                connection.commit();
            } finally
            {
                connection.rollback();
                connection.setAutoCommit(true);
            }
        }
        try (Connection connection = dataSource.getConnection())
        {
            assertEquals(backend, backend(connection), "Must reuse the same physical PostgreSQL connection");
            assertEquals("pg_catalog", connection.getSchema());
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement())
            {
                statement.execute("SET LOCAL search_path TO " + second);
                try (ResultSet rows = statement.executeQuery("SELECT patient_number FROM patients"))
                {
                    assertTrue(rows.next());
                    assertEquals("SECOND", rows.getString(1));
                }
                java.sql.SQLException error = assertThrows(java.sql.SQLException.class,
                    () -> statement.execute("SELECT 1 / 0"));
                assertEquals("22012", error.getSQLState());
            } finally
            {
                connection.rollback();
                connection.setAutoCommit(true);
            }
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement())
        {
            assertEquals(backend, backend(connection));
            assertEquals("pg_catalog", connection.getSchema());
            java.sql.SQLException error = assertThrows(java.sql.SQLException.class,
                () -> statement.executeQuery("SELECT * FROM patients"));
            assertEquals("42P01", error.getSQLState());
        }
        // JDBC transaction-scoping characterization only: production Hibernate routing does not exist yet.
    }

    private int backend(Connection connection) throws Exception
    {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT pg_backend_pid()"))
        {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }
}
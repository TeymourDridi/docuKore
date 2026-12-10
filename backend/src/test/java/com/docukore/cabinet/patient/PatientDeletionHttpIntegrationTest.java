package com.docukore.cabinet.patient;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Permanent chart and scoped clinical deletion through real sessions and PostgreSQL. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PatientDeletionHttpIntegrationTest extends SharedSpringBootTest
{
    /** Class-owned platform fixtures. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("delete_platform");
    /** Fictional account setup. */
    private static final String PASSWORD = "Fictional-deletion-test-passphrase!";
    /** Request and response codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Patient confirmation precondition. */
    private static final String CONFIRMATION = "X-Deletion-Confirmation";
    /** Test runtime pool, closed before fixture teardown. */
    private final HikariDataSource dataSource;
    /** Class-owned cabinet schemas. */
    private final OwnedTestDatabase.Scope resources;
    /** Fixture-owner database access. */
    private final JdbcTemplate jdbc = PLATFORM.jdbc();
    /** Encoder for fictional accounts. */
    private final PasswordEncoder passwords;
    /** Actual server port. */
    private final int port;
    /** Cabinet opener. */
    private UUID owner;
    /** Independent owner membership. */
    private UUID coOwner;
    /** Write-enabled secretary without deletion authority. */
    private UUID member;
    /** Clinic in which tests operate. */
    private TestFixtures.CabinetFixture first;
    /** Independent clinic for tenant isolation. */
    private TestFixtures.CabinetFixture second;

    PatientDeletionHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
                                       PasswordEncoder passwords)
    {
        this.port = port;
        this.dataSource = dataSource;
        this.passwords = passwords;
        this.resources = OwnedTestDatabase.scope(PLATFORM.migratorDataSource());
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @BeforeAll
    void fixtures()
    {
        owner = account();
        coOwner = account();
        member = account();
        UUID other = account();
        first = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        second = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), other, resources);
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), owner, "OWNER", "DOCTOR");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), coOwner, "OWNER", "DOCTOR");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), member, "MEMBER", "SECRETARY");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), second.cabinetId(), other, "OWNER", "DOCTOR");
        jdbc.update("INSERT INTO " + platformTable("membership_permissions")
            + " (id, membership_id, permission_code, granted_at) SELECT ?, id, 'READ_WRITE', now() FROM "
            + platformTable("cabinet_memberships") + " WHERE cabinet_id = ? AND user_id = ?",
            UUID.randomUUID(), first.cabinetId(), member);
    }

    @AfterAll
    void removeOnlyOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }

    @Test
    void coOwnerDeletesChartAndClinicalHistoryButKeepsAuditAndUnrelatedRecords() throws Exception
    {
        Browser browser = login(coOwner);
        String phone = "+33101010203";
        UUID patient = UUID.fromString(json(browser.json("POST", "/api/patients", Map.of(
            "firstName", "Fictional", "familyName", "Chart", "phone", "+33101010202",
            "initialNote", "Fictional chart note")), 201).get("id").asString());
        json(browser.json("PATCH", path(patient), Map.of("phone", phone)), 200);
        assertEquals(2, count(first, "patient_contacts", "patient_id", patient));
        UUID consultation = consultation(first, patient);
        UUID allergy = allergy(first, patient);
        UUID condition = condition(first, patient);
        UUID alert = alert(first, patient);
        UUID neighbor = patient(first);
        UUID neighborAllergy = allergy(first, neighbor);
        identityRows(patient);
        identityRows(neighbor);
        for (String name : identityTables())
        {
            assertTrue(count(first, name, "patient_id", patient) > 0, name);
            assertEquals(1, count(first, name, "patient_id", neighbor), name);
        }
        UUID foreign = patient(second);
        JsonNode impact = impact(browser, patient);
        for (String key : new String[]{"consultations", "allergies", "conditions", "medicalAlerts"})
        {
            assertEquals(1, impact.get(key).asInt());
        }
        assertEquals(0, impact.get("documents").asInt());
        assertEquals(0, impact.get("documentBytes").asLong());
        assertEquals(0, impact.get("incompleteUploads").asInt());
        assertEquals(8, impact.size());
        assertFalse(impact.toString().contains("Fictional"));
        deleted(browser.delete(path(patient), token(impact), true));
        assertEquals(0, count(first, "patients", "id", patient));
        for (String name : identityTables())
        {
            assertEquals(0, count(first, name, "patient_id", patient), name);
            assertEquals(1, count(first, name, "patient_id", neighbor), name);
        }
        assertEquals(0, count(first, "consultations", "id", consultation));
        assertEquals(0, count(first, "patient_allergies", "id", allergy));
        assertEquals(0, count(first, "patient_conditions", "id", condition));
        assertEquals(0, count(first, "patient_medical_alerts", "id", alert));
        assertEquals(1, count(first, "patients", "id", neighbor));
        assertEquals(1, count(first, "patient_allergies", "id", neighborAllergy));
        assertEquals(1, count(second, "patients", "id", foreign));
        assertAudit(patient, "patient", "CREATE", coOwner);
        assertAudit(patient, "patient", "DELETE", coOwner);
        assertAudit(consultation, "consultation", "DELETE", coOwner);
        assertAudit(allergy, "patient_allergy", "DELETE", coOwner);
        assertAudit(condition, "patient_condition", "DELETE", coOwner);
        assertAudit(alert, "patient_medical_alert", "DELETE", coOwner);
        json(browser.json("POST", "/api/patients", Map.of(
            "firstName", "Fictional", "familyName", "Reused phone", "phone", phone)), 201);
    }

    @Test
    void requiresConfirmationAndRejectsTamperingAndContentChanges() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID other = patient(first);
        UUID allergy = allergy(first, patient);
        String original = token(impact(browser, patient));
        error(browser.delete(path(patient), null, true), 428, "DELETION_CONFIRMATION_REQUIRED");
        String tampered = (original.startsWith("A") ? "B" : "A") + original.substring(1);
        error(browser.delete(path(patient), tampered, true), 409, "DELETION_CONFIRMATION_STALE");
        error(browser.delete(path(other), original, true), 409, "DELETION_CONFIRMATION_STALE");
        json(browser.json("PATCH", path(patient) + "/allergies/" + allergy,
            Map.of("allergenName", "Fictional edit")), 200);
        error(browser.delete(path(patient), original, true), 409, "DELETION_CONFIRMATION_STALE");
        JsonNode edited = impact(browser, patient);
        assertNotEquals(original, token(edited));
        jdbc.update("DELETE FROM " + table(first, "patient_allergies") + " WHERE id = ?", allergy);
        UUID replacement = allergy(first, patient);
        assertEquals(edited.get("allergies"), impact(browser, patient).get("allergies"));
        error(browser.delete(path(patient), token(edited), true), 409, "DELETION_CONFIRMATION_STALE");
        assertEquals(1, count(first, "patient_allergies", "id", replacement));
        assertEquals(1, count(first, "patients", "id", patient));
    }

    @Test
    void authenticatesChecksCsrfAndDoesNotUseRequestedPatientForTenantSelection() throws Exception
    {
        UUID patient = patient(first);
        UUID foreign = patient(second);
        Browser browser = login(owner);
        String token = token(impact(browser, patient));
        assertEquals(401, new Browser(port).get(path(patient) + "/deletion-impact").statusCode());
        assertEquals(403, browser.delete(path(patient), token, false).statusCode());
        Browser writer = login(member);
        error(writer.get(path(patient) + "/deletion-impact"), 403, "ACCESS_DENIED");
        error(writer.delete(path(patient), token, true), 403, "ACCESS_DENIED");
        error(browser.get(path(foreign) + "/deletion-impact"), 404, "PATIENT_NOT_FOUND");
        error(browser.delete(path(foreign), token, true), 404, "PATIENT_NOT_FOUND");
        assertEquals(1, count(first, "patients", "id", patient));
        assertEquals(1, count(second, "patients", "id", foreign));
    }

    @Test
    void nestedDeleteRemovesOnlyTheSpecifiedChildAndAlertsListShowsMinimalFields() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID other = patient(first);
        UUID keep = allergy(first, patient);
        UUID removedAllergy = allergy(first, patient);
        UUID removedCondition = condition(first, patient);
        UUID removedConsultation = consultation(first, patient);
        UUID removedAlert = alert(first, patient);
        JsonNode alert = json(browser.get(path(patient) + "/medical-alerts"), 200).get(0);
        assertEquals(4, alert.size());
        assertEquals(removedAlert.toString(), alert.get("id").asString());
        assertEquals("Fictional alert", alert.get("description").asString());
        assertFalse(alert.get("isActive").asBoolean());
        assertAudit(patient, "medical_record", "VIEW", owner);
        error(browser.delete(path(other) + "/medical-alerts/" + removedAlert, null, true),
            404, "PATIENT_MEDICAL_ALERT_NOT_FOUND");
        error(browser.delete(path(other) + "/allergies/" + removedAllergy, null, true),
            404, "PATIENT_ALLERGY_NOT_FOUND");
        deleted(browser.delete(path(patient) + "/allergies/" + removedAllergy, null, true));
        deleted(browser.delete(path(patient) + "/conditions/" + removedCondition, null, true));
        deleted(browser.delete(path(patient) + "/consultations/" + removedConsultation, null, true));
        deleted(browser.delete(path(patient) + "/medical-alerts/" + removedAlert, null, true));
        assertEquals(1, count(first, "patient_allergies", "id", keep));
        assertEquals(1, count(first, "patients", "id", patient));
        assertEquals(0, count(first, "patient_allergies", "id", removedAllergy));
        assertEquals(0, count(first, "patient_conditions", "id", removedCondition));
        assertEquals(0, count(first, "consultations", "id", removedConsultation));
        assertEquals(0, count(first, "patient_medical_alerts", "id", removedAlert));
        assertAudit(removedAlert, "patient_medical_alert", "DELETE", owner);
    }

    @Test
    void rejectingTheFinalChartAuditRollsBackTheParentChildrenAndEarlierAudits() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID allergy = allergy(first, patient);
        String token = token(impact(browser, patient));
        String audit = table(first, "audit_logs");
        // Fixture-local CHECK denies only this fictional chart's final audit insert.
        jdbc.execute("ALTER TABLE " + audit + " ADD CONSTRAINT reject_test_chart_audit CHECK"
            + " (operation <> 'DELETE' OR entity_id <> '" + patient + "'::uuid) NOT VALID");
        try
        {
            assertEquals(500, browser.delete(path(patient), token, true).statusCode());
            assertEquals(1, count(first, "patients", "id", patient));
            assertEquals(1, count(first, "patient_allergies", "id", allergy));
            assertEquals(0, count(first, "audit_logs", "entity_id", allergy));
            assertEquals(0, count(first, "audit_logs", "entity_id", patient));
        } finally
        {
            jdbc.execute("ALTER TABLE " + audit + " DROP CONSTRAINT reject_test_chart_audit");
        }
        deleted(browser.delete(path(patient), token, true));
    }

    @Test
    void delegatedMemberDeletesThenLosesAuthorityWhenWriteOrTheStoredDeletionGrantIsRevoked() throws Exception
    {
        UUID actor = account();
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), actor, "MEMBER", "SECRETARY");
        UUID membership = jdbc.queryForObject("SELECT id FROM " + platformTable("cabinet_memberships")
            + " WHERE cabinet_id = ? AND user_id = ?", UUID.class, first.cabinetId(), actor);
        String write = "/api/cabinet/team/members/" + membership + "/read-write";
        String deletion = "/api/cabinet/deletion-permissions/" + membership;
        Browser administrator = login(coOwner);
        Browser delegated = login(actor);
        UUID removed = patient(first);
        UUID removedAllergy = allergy(first, removed);
        UUID retained = patient(first);
        UUID retainedAllergy = allergy(first, retained);

        deleted(administrator.json("PUT", write, Map.of("granted", true)));
        error(delegated.delete(path(removed), null, true), 403, "ACCESS_DENIED");
        deleted(administrator.json("PUT", deletion, Map.of("granted", true)));
        deleted(delegated.delete(path(removed), token(impact(delegated, removed)), true));
        assertEquals(0, count(first, "patients", "id", removed));
        assertEquals(0, count(first, "patient_allergies", "id", removedAllergy));
        assertAudit(removed, "patient", "DELETE", actor, "SECRETARY");
        assertAudit(removedAllergy, "patient_allergy", "DELETE", actor, "SECRETARY");

        String preview = token(impact(delegated, retained));
        deleted(administrator.json("PUT", write, Map.of("granted", false)));
        error(delegated.delete(path(retained), preview, true), 403, "ACCESS_DENIED");
        error(delegated.delete(path(retained) + "/allergies/" + retainedAllergy, null, true), 403, "ACCESS_DENIED");
        assertEquals(1L, permissionCount(membership, "DELETE_RECORDS", false));
        JsonNode roster = json(administrator.get("/api/cabinet/team/members"), 200);
        JsonNode inactiveGrant = roster.valueStream()
            .filter(row -> membership.toString().equals(row.get("membershipId").asString())).findFirst().orElseThrow();
        assertEquals("NONE", inactiveGrant.get("effectiveAccess").asString());
        assertTrue(inactiveGrant.get("deletionGranted").asBoolean());
        assertFalse(inactiveGrant.get("canDeleteRecords").asBoolean());
        assertTrue(inactiveGrant.get("canRevokeDeletion").asBoolean());

        deleted(administrator.json("PUT", deletion, Map.of("granted", false)));
        assertEquals(1L, permissionCount(membership, "DELETE_RECORDS", true));
        assertEquals(0L, permissionCount(membership, "DELETE_RECORDS", false));
        deleted(administrator.json("PUT", write, Map.of("granted", true)));
        assertEquals(1L, permissionCount(membership, "READ_WRITE", false));
        error(delegated.delete(path(retained), preview, true), 403, "ACCESS_DENIED");
        error(delegated.delete(path(retained) + "/allergies/" + retainedAllergy, null, true), 403, "ACCESS_DENIED");
        assertEquals(1, count(first, "patients", "id", retained));
        assertEquals(1, count(first, "patient_allergies", "id", retainedAllergy));
        assertEquals(0L, deletionAuditCount(retained));
        assertEquals(0L, deletionAuditCount(retainedAllergy));
    }

    @Test
    void chartDeletionWaitsForAnInFlightClinicalEditThenRejectsItsStalePreview() throws Exception
    {
        UUID patient = patient(first);
        UUID consultation = consultation(first, patient);
        Browser editor = login(owner);
        Browser deleting = login(coOwner);
        String preview = token(impact(deleting, patient));
        String note = "Fictional concurrent clinical edit";
        try (var executor = Executors.newFixedThreadPool(2))
        {
            Future<HttpResponse<String>> edit;
            Future<HttpResponse<String>> deletion;
            try (Connection gate = PLATFORM.migratorDataSource().getConnection())
            {
                gate.setAutoCommit(false);
                try
                {
                    int gatePid = lockRow(gate, "consultations", consultation);
                    edit = executor.submit(() -> editor.json("PATCH", path(patient) + "/consultations/" + consultation,
                        Map.of("note", note)));
                    // The real HTTP edit holds the parent KEY SHARE gate while blocked on its child row.
                    int editorPid = awaitBlockedRequest(gatePid, edit);
                    deletion = executor.submit(() -> deleting.delete(path(patient), preview, true));
                    awaitBlockedRequest(editorPid, deletion);
                } finally
                {
                    gate.rollback();
                }
            }
            assertEquals(note, json(edit.get(25, TimeUnit.SECONDS), 200).get("note").asString());
            error(deletion.get(25, TimeUnit.SECONDS), 409, "DELETION_CONFIRMATION_STALE");
        }
        assertEquals(1, count(first, "patients", "id", patient));
        assertEquals(1, count(first, "consultations", "id", consultation));
        assertEquals(note, jdbc.queryForObject("SELECT note FROM " + table(first, "consultations")
            + " WHERE id = ?", String.class, consultation));
        assertAudit(consultation, "consultation", "UPDATE", owner);
        assertEquals(0L, deletionAuditCount(patient));
        assertEquals(0L, deletionAuditCount(consultation));
        deleted(deleting.delete(path(patient), token(impact(deleting, patient)), true));
        assertEquals(0, count(first, "patients", "id", patient));
        assertEquals(0, count(first, "consultations", "id", consultation));
        assertAudit(consultation, "consultation", "UPDATE", owner);
        assertAudit(consultation, "consultation", "DELETE", coOwner);
    }

    @Test
    void clinicalCreationQueuedBehindChartDeletionCannotWriteAnOrphanOrAuditSuccess() throws Exception
    {
        UUID patient = patient(first);
        Browser deleting = login(coOwner);
        Browser creating = login(owner);
        String preview = token(impact(deleting, patient));
        String creates = "SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_type = 'consultation' AND operation = 'CREATE' AND user_id = ?";
        long earlierCreates = jdbc.queryForObject(creates, Long.class, owner);
        try (var executor = Executors.newFixedThreadPool(2))
        {
            Future<HttpResponse<String>> deletion;
            Future<HttpResponse<String>> creation;
            try (Connection gate = PLATFORM.migratorDataSource().getConnection())
            {
                gate.setAutoCommit(false);
                try
                {
                    int gatePid = lockRow(gate, "patients", patient);
                    deletion = executor.submit(() -> deleting.delete(path(patient), preview, true));
                    int deletePid = awaitBlockedRequest(gatePid, deletion);
                    creation = executor.submit(() -> creating.json("POST", path(patient) + "/consultations",
                        Map.of("consultationDate", "2000-01-01T00:00:00Z", "note", "Fictional queued visit")));
                    // A confirmed lock-queue edge, not timing, places the creator behind the deletion.
                    awaitBlockedRequest(deletePid, creation);
                } finally
                {
                    gate.rollback();
                }
            }
            deleted(deletion.get(25, TimeUnit.SECONDS));
            error(creation.get(25, TimeUnit.SECONDS), 404, "PATIENT_NOT_FOUND");
        }
        assertEquals(0, count(first, "patients", "id", patient));
        assertEquals(0, count(first, "consultations", "patient_id", patient));
        assertAudit(patient, "patient", "DELETE", coOwner);
        assertEquals(earlierCreates, jdbc.queryForObject(creates, Long.class, owner));
    }

    private int lockRow(Connection gate, String name, UUID id) throws SQLException
    {
        try (var statement = gate.prepareStatement("SELECT pg_catalog.pg_backend_pid() FROM "
            + table(first, name) + " WHERE id = ? FOR UPDATE"))
        {
            statement.setObject(1, id);
            try (var row = statement.executeQuery())
            {
                assertTrue(row.next());
                return row.getInt(1);
            }
        }
    }

    private int awaitBlockedRequest(int blockerPid, Future<HttpResponse<String>> response) throws Exception
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline)
        {
            List<Integer> blocked = jdbc.queryForList("SELECT pid FROM pg_catalog.pg_stat_activity"
                + " WHERE datname = current_database() AND ? = ANY(pg_catalog.pg_blocking_pids(pid))",
                Integer.class, blockerPid);
            if (!blocked.isEmpty())
            {
                return blocked.getFirst();
            }
            if (response.isDone())
            {
                throw new AssertionError("Clinical request completed before its expected lock wait: "
                    + response.get().statusCode());
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Clinical request did not wait behind the expected PostgreSQL lock holder");
    }

    private long permissionCount(UUID membership, String code, boolean includeRevoked)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + platformTable("membership_permissions")
            + " WHERE membership_id = ? AND permission_code = ?" + (includeRevoked ? "" : " AND revoked_at IS NULL"),
            Long.class, membership, code);
    }

    private long deletionAuditCount(UUID id)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_id = ? AND operation = 'DELETE'", Long.class, id);
    }

    private void identityRows(UUID patient)
    {
        jdbc.update("INSERT INTO " + table(first, "patient_names")
            + " (id, patient_id, name_type, given_name, family_name, created_at)"
            + " VALUES (?, ?, 'FORMER', 'Fictional', 'Former', now())", UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + table(first, "patient_identifiers")
            + " (id, patient_id, identifier_type, identifier_value, created_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional identifier', now())", UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + table(first, "patient_administrative_identity")
            + " (id, patient_id, updated_at) VALUES (?, ?, now())", UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + table(first, "patient_contacts")
            + " (id, patient_id, contact_type, value, created_at)"
            + " VALUES (?, ?, 'EMAIL', 'fictional@example.invalid', now())",
            UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + table(first, "patient_addresses")
            + " (id, patient_id, address_type, street_address_line_1, city, created_at)"
            + " VALUES (?, ?, 'RESIDENTIAL', 'Fictional street', 'Fictional city', now())", UUID.randomUUID(), patient);
        jdbc.update("INSERT INTO " + table(first, "patient_emergency_contacts")
            + " (id, patient_id, relationship, full_name, created_at)"
            + " VALUES (?, ?, 'OTHER', 'Fictional contact', now())", UUID.randomUUID(), patient);
    }

    private static List<String> identityTables()
    {
        return List.of("patient_names", "patient_identifiers", "patient_administrative_identity", "patient_contacts",
            "patient_addresses", "patient_emergency_contacts");
    }

    private UUID account()
    {
        UUID id = TestFixtures.createUser(jdbc, PLATFORM.schema());
        jdbc.update("UPDATE " + platformTable("users") + " SET password_hash = ? WHERE id = ?",
            passwords.encode(PASSWORD), id);
        return id;
    }

    private UUID patient(TestFixtures.CabinetFixture tenant)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(tenant, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional', 'Chart', now(), now())", id, tenant.cabinetId(), id.toString());
        return id;
    }

    private UUID consultation(TestFixtures.CabinetFixture tenant, UUID patient)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(tenant, "consultations")
            + " (id, patient_id, consultation_date, note, created_at, updated_at)"
            + " VALUES (?, ?, now(), 'Fictional visit', now(), now())", id, patient);
        return id;
    }

    private UUID allergy(TestFixtures.CabinetFixture tenant, UUID patient)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(tenant, "patient_allergies")
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, is_active, created_at,"
            + " updated_at, created_by) VALUES (?, ?, 'DRUG', 'Fictional allergen', 'UNKNOWN', false,"
            + " now(), now(), ?)", id, patient, owner);
        return id;
    }

    private UUID condition(TestFixtures.CabinetFixture tenant, UUID patient)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(tenant, "patient_conditions")
            + " (id, patient_id, condition_name, is_active, created_at, updated_at, created_by)"
            + " VALUES (?, ?, 'Fictional condition', false, now(), now(), ?)", id, patient, owner);
        return id;
    }

    private UUID alert(TestFixtures.CabinetFixture tenant, UUID patient)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(tenant, "patient_medical_alerts")
            + " (id, patient_id, alert_type, alert_description, severity, effective_from, is_active,"
            + " created_at, created_by) VALUES (?, ?, 'OTHER', 'Fictional alert', 'INFO', now(), false,"
            + " now(), ?)", id, patient, owner);
        return id;
    }

    private long count(TestFixtures.CabinetFixture tenant, String table, String key, UUID id)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(tenant, table) + " WHERE "
            + OwnedTestDatabase.identifier(key) + " = ?", Long.class, id);
    }

    private void assertAudit(UUID id, String type, String operation, UUID actor)
    {
        assertAudit(id, type, operation, actor, "OWNER");
    }

    private void assertAudit(UUID id, String type, String operation, UUID actor, String role)
    {
        var audit = jdbc.queryForMap("SELECT cabinet_id, user_id, user_role, previous_values, new_values,"
            + " changed_fields, metadata FROM " + table(first, "audit_logs")
            + " WHERE entity_type = ? AND entity_id = ? AND operation = ?", type, id, operation);
        assertEquals(actor, audit.get("user_id"));
        assertEquals(first.cabinetId(), audit.get("cabinet_id"));
        assertEquals(role, audit.get("user_role"));
        for (String key : new String[]{"previous_values", "new_values", "changed_fields", "metadata"})
        {
            assertNull(audit.get(key));
        }
    }

    private Browser login(UUID account) throws Exception
    {
        Browser browser = new Browser(port);
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        assertEquals(200, browser.login(account).statusCode());
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        return browser;
    }

    private static String path(UUID patient)
    {
        return "/api/patients/" + patient;
    }

    private static String table(TestFixtures.CabinetFixture tenant, String name)
    {
        return OwnedTestDatabase.identifier(tenant.schemaName()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static String platformTable(String name)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static JsonNode impact(Browser browser, UUID patient) throws Exception
    {
        return json(browser.get(path(patient) + "/deletion-impact"), 200);
    }

    private static String token(JsonNode impact)
    {
        return impact.get("confirmationToken").asString();
    }

    private static JsonNode json(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    private static void error(HttpResponse<String> response, int status, String code)
    {
        assertEquals(code, json(response, status).get("code").asString());
    }

    private static void deleted(HttpResponse<String> response)
    {
        assertEquals(204, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(response.body().isEmpty());
    }

    /** Cookie-backed client exercising the actual authentication and CSRF filters. */
    private static final class Browser
    {
        /** Application server port. */
        private final int port;
        /** Stores the browser session and CSRF cookie. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** HTTP transport. */
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private Browser(int port)
        {
            this.port = port;
        }

        private HttpResponse<String> get(String path) throws Exception
        {
            return send(request(path).GET());
        }

        private HttpResponse<String> login(UUID account) throws Exception
        {
            String body = "username=" + account + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            return send(csrf(request("/api/auth/login")).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        private HttpResponse<String> json(String method, String path, Map<String, ?> body) throws Exception
        {
            return send(csrf(request(path)).header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
        }

        private HttpResponse<String> delete(String path, String token, boolean withCsrf) throws Exception
        {
            var request = request(path).DELETE();
            if (token != null)
            {
                request.header(CONFIRMATION, token);
            }
            return send(withCsrf ? csrf(request) : request);
        }

        private HttpRequest.Builder csrf(HttpRequest.Builder request)
        {
            String token = cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> "XSRF-TOKEN".equals(cookie.getName())).map(HttpCookie::getValue).findFirst()
                .orElseThrow();
            return request.header("X-XSRF-TOKEN", token);
        }

        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception
        {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(30));
        }
    }
}

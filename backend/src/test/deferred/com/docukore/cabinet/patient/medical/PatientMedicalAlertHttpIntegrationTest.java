package com.docukore.cabinet.patient.medical;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Medical alert contracts across real HTTP, tenant sessions, and PostgreSQL audit transactions. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PatientMedicalAlertHttpIntegrationTest extends SharedSpringBootTest
{
    /** Class-owned platform schema. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("alert_platform");
    /** JSON request and response codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional account password, unrelated to installation credentials. */
    private static final String PASSWORD = "Fictional-alert-test-passphrase!";
    /** Offset input whose last three fractional digits are discarded. */
    private static final String START_INPUT = "2024-06-15T12:30:00.123456789+01:00";
    /** Effective start at PostgreSQL microsecond precision. */
    private static final Instant START = Instant.parse("2024-06-15T11:30:00.123456Z");
    /** Effective end at PostgreSQL microsecond precision. */
    private static final Instant END = Instant.parse("2024-06-15T12:30:00.987654Z");
    /** Fictional clinical description, distinct from the optional code. */
    private static final String DESCRIPTION = "Fictional alert description.";
    /** Minimal valid create document. */
    private static final String CREATE = json(createFields("PRECAUTION", "WARNING"));
    /** Test runtime pool, closed before schema cleanup. */
    private final HikariDataSource dataSource;
    /** Owned tenant schema cleanup. */
    private final OwnedTestDatabase.Scope resources;
    /** Fixture owner's connection, distinct from the restricted HTTP runtime role. */
    private final JdbcTemplate jdbc;
    /** Password encoder for session fixtures. */
    private final PasswordEncoder passwords;
    /** Actual HTTP server port. */
    private final int port;
    /** Doctor in the primary cabinet. */
    private UUID owner;
    /** Doctor in the independent cabinet. */
    private UUID otherOwner;
    /** Secretary with explicit read grant. */
    private UUID reader;
    /** Secretary with explicit read/write grant. */
    private UUID writer;
    /** Secretary without an explicit grant. */
    private UUID ungranted;
    /** Primary cabinet. */
    private TestFixtures.CabinetFixture first;
    /** Independently provisioned cabinet. */
    private TestFixtures.CabinetFixture second;

    PatientMedicalAlertHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
                                           PasswordEncoder passwords)
    {
        this.port = port;
        this.dataSource = dataSource;
        this.passwords = passwords;
        this.jdbc = PLATFORM.jdbc();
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
        String hash = passwords.encode(PASSWORD);
        owner = account(hash);
        otherOwner = account(hash);
        reader = account(hash);
        writer = account(hash);
        ungranted = account(hash);
        first = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        second = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), otherOwner, resources);
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), owner, "OWNER", "DOCTOR");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), second.cabinetId(), otherOwner, "OWNER", "DOCTOR");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), reader, "MEMBER", "SECRETARY");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), writer, "MEMBER", "SECRETARY");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), ungranted, "MEMBER", "SECRETARY");
        grant(reader, "READ");
        grant(writer, "READ_WRITE");
    }

    @AfterAll
    void removeOnlyOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }

    @Test
    void createsAnActiveAlertWithNormalizedValuesAndValueFreeAudit() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(writer);
        var fields = new HashMap<>(createFields("INTERACTION_WARNING", "CRITICAL"));
        fields.put("alertDescription", "  " + DESCRIPTION + "  ");
        fields.put("alertCode", "  FIXTURE-01  ");
        fields.put("effectiveUntil", "2024-06-15T08:30:00.987654999-04:00");

        JsonNode saved = response(browser.write("POST", path(patient), json(fields), true), 201);
        UUID alert = id(saved);
        Map<String, Object> stored = alertState(first, alert);
        assertEquals(11, saved.size());
        assertEquals(patient.toString(), saved.get("patientId").asString());
        assertEquals("INTERACTION_WARNING", saved.get("alertType").asString());
        assertEquals("CRITICAL", saved.get("severity").asString());
        assertEquals("FIXTURE-01", saved.get("alertCode").asString());
        assertEquals(DESCRIPTION, saved.get("alertDescription").asString());
        assertEquals(START, timestamp(saved, "effectiveFrom"));
        assertEquals(END, timestamp(saved, "effectiveUntil"));
        assertTrue(saved.get("isActive").asBoolean());
        assertEquals(timestamp(saved, "createdAt"), timestamp(saved, "updatedAt"));
        assertEquals(patient, stored.get("patient_id"));
        assertEquals("INTERACTION_WARNING", stored.get("alert_type"));
        assertEquals("CRITICAL", stored.get("severity"));
        assertEquals("FIXTURE-01", stored.get("alert_code"));
        assertEquals(DESCRIPTION, stored.get("alert_description"));
        assertEquals(START, ((Timestamp) stored.get("effective_from")).toInstant());
        assertEquals(END, ((Timestamp) stored.get("effective_until")).toInstant());
        assertEquals(true, stored.get("is_active"));
        assertEquals(writer, stored.get("created_by"));
        assertEquals(timestamp(saved, "createdAt"), ((Timestamp) stored.get("created_at")).toInstant());
        assertEquals(timestamp(saved, "updatedAt"), ((Timestamp) stored.get("updated_at")).toInstant());
        assertEquals(saved, response(browser.get(path(patient)), 200).get(0));
        assertAudit(first, alert, "CREATE", writer);
    }

    @Test
    void acceptsAllSupportedAlertTypesAndSeveritiesAndNormalizesBlankCodeToNull() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        List<String> types = List.of("CONTRAINDICATION", "PRECAUTION", "INTERACTION_WARNING",
            "PROCEDURE_RESTRICTION", "INFECTIOUS", "OTHER");
        List<String> severities = List.of("INFO", "WARNING", "CRITICAL", "INFO", "WARNING", "CRITICAL");
        for (int index = 0; index < types.size(); index++)
        {
            String type = types.get(index);
            String severity = severities.get(index);
            var fields = new HashMap<>(createFields(type, severity));
            fields.put("alertCode", "   ");
            JsonNode saved = response(browser.write("POST", path(patient), json(fields), true), 201);
            assertEquals(type, saved.get("alertType").asString());
            assertEquals(severity, saved.get("severity").asString());
            assertTrue(saved.get("alertCode").isNull());
            assertTrue(saved.get("effectiveUntil").isNull());
        }
        assertEquals(6L, alertCount(first, patient));
    }

    @Test
    void invalidCreateFieldsDoNotPersistAnAlert() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        for (String required : List.of("alertType", "alertDescription", "severity", "effectiveFrom"))
        {
            var fields = new HashMap<>(createFields("PRECAUTION", "WARNING"));
            fields.remove(required);
            assertError(browser.write("POST", path(patient), json(fields), true), 400, "INVALID_INPUT");
        }
        for (Map.Entry<String, ?> invalid : Map.<String, Object>of(
            "alertType", "UNKNOWN", "severity", "SEVERE", "alertDescription", "  ", "alertCode", "x".repeat(101),
            "effectiveFrom", "2024-06-15T12:30:00", "effectiveUntil", "2024-06-15T12:30:00.123456999+01:00",
            "isActive", false, "patientId", UUID.randomUUID())
            .entrySet())
        {
            var fields = new HashMap<>(createFields("PRECAUTION", "WARNING"));
            fields.put(invalid.getKey(), invalid.getValue());
            assertError(browser.write("POST", path(patient), json(fields), true), 400, "INVALID_INPUT");
        }
        assertEquals(0L, alertCount(first, patient));
    }

    @Test
    void patchValidatesTheNormalizedIntervalAfterMergingWithStoredEnds() throws Exception
    {
        UUID patient = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        Browser browser = login(owner);
        String endpoint = path(patient, alert);
        Map<String, Object> before = alertState(first, alert);
        for (String invalid : List.of(
            "{\"effectiveFrom\":\"2024-06-15T14:30:00.987654999+02:00\"}",
            "{\"effectiveUntil\":\"2024-06-15T07:30:00.123455999-04:00\"}",
            "{\"effectiveUntil\":\"2024-06-15T12:30:00.123456999+01:00\"}",
            "{\"effectiveUntil\":\"2024-02-30T12:30:00Z\"}"))
        {
            assertError(browser.write("PATCH", endpoint, invalid, true), 400, "INVALID_INPUT");
        }
        assertEquals(before, alertState(first, alert));
        assertEquals(0L, auditCount(first, alert));

        JsonNode updated = response(browser.write("PATCH", endpoint,
            "{\"effectiveUntil\":\"2024-06-15T07:30:00.123457999-04:00\"}", true), 200);
        Instant nextMicrosecond = Instant.parse("2024-06-15T11:30:00.123457Z");
        assertEquals(START, timestamp(updated, "effectiveFrom"));
        assertEquals(nextMicrosecond, timestamp(updated, "effectiveUntil"));
        assertEquals(START, timestamp(updated, "createdAt"));
        assertTrue(timestamp(updated, "updatedAt").isAfter(START));
        assertEquals(DESCRIPTION, updated.get("alertDescription").asString());
        Map<String, Object> after = alertState(first, alert);
        assertEquals(nextMicrosecond, ((Timestamp) after.get("effective_until")).toInstant());
        assertEquals(timestamp(updated, "updatedAt"), ((Timestamp) after.get("updated_at")).toInstant());
        assertAudit(first, alert, "UPDATE", owner);
    }

    @Test
    void explicitNullClearsOptionalFieldsWithoutClearingOmittedFields() throws Exception
    {
        UUID patient = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        Browser browser = login(owner);

        JsonNode updated = response(browser.write("PATCH", path(patient, alert),
            "{\"alertCode\":null,\"effectiveUntil\":null}", true), 200);

        assertEquals(alert, id(updated));
        assertEquals("PRECAUTION", updated.get("alertType").asString());
        assertEquals("WARNING", updated.get("severity").asString());
        assertEquals(DESCRIPTION, updated.get("alertDescription").asString());
        assertEquals(START, timestamp(updated, "effectiveFrom"));
        assertTrue(updated.get("alertCode").isNull());
        assertTrue(updated.get("effectiveUntil").isNull());
        Map<String, Object> stored = alertState(first, alert);
        assertNull(stored.get("alert_code"));
        assertNull(stored.get("effective_until"));
        assertAudit(first, alert, "UPDATE", owner);
    }

    @Test
    void rejectsInvalidPatchDocumentsWithoutWritingOrAuditing() throws Exception
    {
        UUID patient = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        Browser browser = login(owner);
        String endpoint = path(patient, alert);
        Map<String, Object> before = alertState(first, alert);
        for (String document : List.of("", "null", "[]", "{\"isActive\":", "{\"isActive\":\"false\"}",
            "{\"alertType\":\"UNSUPPORTED\"}", "{\"severity\":\"SEVERE\"}", "{\"alertDescription\":\"  \"}"))
        {
            assertError(browser.write("PATCH", endpoint, document, true), 400, "INVALID_INPUT");
        }
        for (String field : List.of("alertType", "severity", "alertDescription", "effectiveFrom", "isActive"))
        {
            String document = "{\"" + field + "\":null}";
            assertError(browser.write("PATCH", endpoint, document, true), 400, "INVALID_INPUT");
        }
        for (String field : List.of("unknownField", "id", "patientId", "createdAt", "updatedAt", "cabinetId", "schema"))
        {
            String document = json(Map.of(field, "Fictional unsupported value", "severity", "CRITICAL"));
            assertError(browser.write("PATCH", endpoint, document, true), 400, "INVALID_INPUT");
        }
        assertEquals(before, alertState(first, alert));
        assertEquals(0L, auditCount(first, alert));
    }

    @Test
    void deactivationRetainsTheAlertAndReactivationKeepsItsIdentityAndEffectiveWindow() throws Exception
    {
        UUID patient = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        Browser browser = login(writer);
        String endpoint = path(patient, alert);
        JsonNode original = response(browser.get(path(patient)), 200).get(0);

        JsonNode inactive = response(browser.write("PATCH", endpoint, "{\"isActive\":false}", true), 200);
        assertFalse(inactive.get("isActive").asBoolean());
        assertEquals(false, alertState(first, alert).get("is_active"));
        assertEquals(inactive, response(browser.get(path(patient)), 200).get(0));
        assertEquals(1L, alertCount(first, patient));
        assertAudit(first, alert, "UPDATE", writer);

        JsonNode restored = response(browser.write("PATCH", endpoint, "{\"isActive\":true}", true), 200);
        assertTrue(restored.get("isActive").asBoolean());
        assertEquals(restored, response(browser.get(path(patient)), 200).get(0));
        assertEquals(true, alertState(first, alert).get("is_active"));
        for (String field : List.of("id", "patientId", "alertType", "severity", "alertCode", "alertDescription",
            "effectiveFrom", "effectiveUntil", "createdAt"))
        {
            assertEquals(original.get(field), inactive.get(field));
            assertEquals(original.get(field), restored.get(field));
        }
        assertEquals(1L, alertCount(first, patient));
        assertEquals(2L, auditCount(first, alert));
    }

    @Test
    void emptyAndNormalizedEquivalentPatchesDoNotWriteOrAudit() throws Exception
    {
        UUID patient = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        Browser browser = login(owner);
        JsonNode original = response(browser.get(path(patient)), 200).get(0);
        Map<String, Object> before = alertState(first, alert);
        String equivalent = json(Map.of("effectiveFrom", START_INPUT, "alertCode", "  FIXTURE-01  ",
            "alertDescription", "  " + DESCRIPTION + "  ", "effectiveUntil", "2024-06-15T08:30:00.987654999-04:00"));

        for (String document : List.of("{}", equivalent))
        {
            assertEquals(original, response(browser.write("PATCH", path(patient, alert), document, true), 200));
            assertEquals(before, alertState(first, alert));
            assertEquals(0L, auditCount(first, alert));
        }
    }

    @Test
    void listsActiveThenInactiveHistoryBySeverityCreationTimeAndPostgresUuidOrder() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        assertEquals(JSON.readTree("[]"), response(browser.get(path(patient)), 200));
        UUID olderCritical = UUID.randomUUID();
        UUID lowerId = new UUID(0, 1);
        UUID higherId = new UUID(Long.MIN_VALUE, 1);
        UUID warning = UUID.randomUUID();
        UUID info = UUID.randomUUID();
        UUID inactiveCritical = UUID.randomUUID();
        UUID inactiveInfo = UUID.randomUUID();
        Instant newer = START.plusSeconds(3);
        fixtureAlert(first, patient, inactiveInfo, "INFO", false, newer.plusSeconds(1), DESCRIPTION);
        fixtureAlert(first, patient, inactiveCritical, "CRITICAL", false, newer, "Fictional inactive alert.");
        fixtureAlert(first, patient, higherId, "CRITICAL", true, newer, DESCRIPTION);
        fixtureAlert(first, patient, olderCritical, "CRITICAL", true, START, DESCRIPTION);
        fixtureAlert(first, patient, lowerId, "CRITICAL", true, newer, DESCRIPTION);
        fixtureAlert(first, patient, info, "INFO", true, newer.plusSeconds(1), DESCRIPTION);
        fixtureAlert(first, patient, warning, "WARNING", true, newer.plusSeconds(1), DESCRIPTION);
        fixtureAlert(first, patient(first), UUID.randomUUID(), "CRITICAL", true, newer, DESCRIPTION);

        JsonNode alerts = response(browser.get(path(patient)), 200);
        assertIds(alerts, List.of(lowerId, higherId, olderCritical, warning, info, inactiveCritical, inactiveInfo));
        assertTrue(alerts.get(0).get("isActive").asBoolean());
        assertFalse(alerts.get(5).get("isActive").asBoolean());
        assertEquals("Fictional inactive alert.", alerts.get(5).get("alertDescription").asString());
    }

    @Test
    void patientLookupRejectsUnknownForeignAndWrongCabinetIdsWithoutWriting() throws Exception
    {
        Browser browser = login(owner);
        UUID foreign = patient(second);
        UUID misfiled = UUID.randomUUID();
        fixturePatient(first, second.cabinetId(), misfiled);
        UUID alert = UUID.randomUUID();
        fixtureAlert(second, foreign, alert, "WARNING", true, START, DESCRIPTION);
        Map<String, Object> before = alertState(second, alert);
        for (UUID patient : List.of(UUID.randomUUID(), foreign, misfiled))
        {
            assertError(browser.get(path(patient)), 404, "PATIENT_NOT_FOUND");
            assertError(browser.write("POST", path(patient), CREATE, true), 404, "PATIENT_NOT_FOUND");
            assertError(browser.write("PATCH", path(patient, alert), "{\"severity\":\"INFO\"}", true),
                404, "PATIENT_NOT_FOUND");
        }
        assertEquals(0L, alertCount(first, misfiled));
        assertEquals(1L, alertCount(second, foreign));
        assertEquals(before, alertState(second, alert));
        assertEquals(0L, auditCount(second, alert));
    }

    @Test
    void patchRejectsUnknownAlertsAndAlertsOwnedByAnotherPatientInTheSameCabinet() throws Exception
    {
        Browser browser = login(owner);
        UUID patient = patient(first);
        UUID sibling = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        Map<String, Object> before = alertState(first, alert);
        String change = "{\"severity\":\"CRITICAL\"}";

        assertError(browser.write("PATCH", path(patient, UUID.randomUUID()), change, true),
            404, "PATIENT_MEDICAL_ALERT_NOT_FOUND");
        assertError(browser.write("PATCH", path(sibling, alert), change, true),
            404, "PATIENT_MEDICAL_ALERT_NOT_FOUND");
        assertEquals(before, alertState(first, alert));
        assertEquals(0L, auditCount(first, alert));
    }

    @Test
    void usesSessionTenantForReadsAndWritesEvenWhenPatientAndAlertIdsCollide() throws Exception
    {
        UUID patient = patient(first);
        UUID shared = UUID.randomUUID();
        UUID foreignOnly = UUID.randomUUID();
        fixturePatient(second, second.cabinetId(), patient);
        fixtureAlert(first, patient, shared, "WARNING", true, START, "Fictional local alert.");
        fixtureAlert(second, patient, shared, "INFO", true, START, "Fictional foreign alert.");
        fixtureAlert(second, patient, foreignOnly, "CRITICAL", true, START, DESCRIPTION);
        Map<String, Object> before = alertState(second, shared);
        Browser local = login(owner);
        Browser foreign = login(otherOwner);
        String query = "?cabinetId=" + second.cabinetId() + "&schema=" + second.schemaName();

        JsonNode localAlerts = response(local.get(path(patient) + query), 200);
        assertIds(localAlerts, List.of(shared));
        assertEquals("Fictional local alert.", localAlerts.get(0).get("alertDescription").asString());
        assertError(local.write("PATCH", path(patient, foreignOnly) + query, "{\"severity\":\"INFO\"}", true),
            404, "PATIENT_MEDICAL_ALERT_NOT_FOUND");
        JsonNode updated = response(local.write("PATCH", path(patient, shared) + query,
            "{\"severity\":\"CRITICAL\"}", true), 200);
        assertEquals("CRITICAL", updated.get("severity").asString());
        UUID created = id(response(local.write("POST", path(patient) + query, CREATE, true), 201));
        assertEquals(2L, alertCount(first, patient));
        assertEquals(2L, alertCount(second, patient));
        JsonNode foreignAlerts = response(foreign.get(path(patient)), 200);
        assertIds(foreignAlerts, List.of(foreignOnly, shared));
        assertEquals("Fictional foreign alert.", foreignAlerts.get(1).get("alertDescription").asString());
        assertEquals(before, alertState(second, shared));
        assertEquals(0L, auditCount(second, shared));
        assertEquals(0L, auditCount(second, foreignOnly));
        assertEquals(0L, auditCount(second, created));
        assertAudit(first, shared, "UPDATE", owner);
        assertAudit(first, created, "CREATE", owner);
    }

    @Test
    void requiresReadPermissionForListsAndWritePermissionAndCsrfForMutations() throws Exception
    {
        UUID patient = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        String collection = path(patient);
        String item = path(patient, alert);
        String change = "{\"severity\":\"CRITICAL\"}";
        Map<String, Object> before = alertState(first, alert);
        Browser anonymous = new Browser(port);
        assertEquals(204, anonymous.get("/api/auth/csrf").statusCode());
        assertError(anonymous.get(collection), 401, "AUTHENTICATION_FAILED");
        assertError(anonymous.write("POST", collection, CREATE, true), 401, "AUTHENTICATION_FAILED");
        assertError(anonymous.write("PATCH", item, change, true), 401, "AUTHENTICATION_FAILED");
        Browser noGrant = login(ungranted);
        assertError(noGrant.get(collection), 403, "ACCESS_DENIED");
        assertError(noGrant.write("POST", collection, CREATE, true), 403, "ACCESS_DENIED");
        assertError(noGrant.write("PATCH", item, change, true), 403, "ACCESS_DENIED");
        Browser readOnly = login(reader);
        assertIds(response(readOnly.get(collection), 200), List.of(alert));
        assertError(readOnly.write("POST", collection, CREATE, true), 403, "ACCESS_DENIED");
        assertError(readOnly.write("PATCH", item, change, true), 403, "ACCESS_DENIED");
        Browser writable = login(writer);
        assertError(writable.write("POST", collection, CREATE, false), 403, "ACCESS_DENIED");
        assertError(writable.write("PATCH", item, change, false), 403, "ACCESS_DENIED");
        assertEquals(1L, alertCount(first, patient));
        assertEquals(before, alertState(first, alert));
        assertEquals(0L, auditCount(first, alert));
    }

    @Test
    void createAuditFailureRollsBackTheNewAlert() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        String auditTable = table(first, "audit_logs");
        jdbc.execute("ALTER TABLE " + auditTable + " ADD CONSTRAINT test_deny_alert_create"
            + " CHECK (entity_type <> 'patient_medical_alert' OR operation <> 'CREATE') NOT VALID");
        try
        {
            assertError(browser.write("POST", path(patient), CREATE, true), 500, "UNAVAILABLE");
            assertEquals(0L, alertCount(first, patient));
        } finally
        {
            jdbc.execute("ALTER TABLE " + auditTable + " DROP CONSTRAINT test_deny_alert_create");
        }
        UUID alert = id(response(browser.write("POST", path(patient), CREATE, true), 201));
        assertAudit(first, alert, "CREATE", owner);
    }

    @Test
    void updateAuditFailureRollsBackTheEntirePatch() throws Exception
    {
        UUID patient = patient(first);
        UUID alert = UUID.randomUUID();
        fixtureAlert(first, patient, alert, "WARNING", true, START, DESCRIPTION);
        Map<String, Object> before = alertState(first, alert);
        Browser browser = login(writer);
        String auditTable = table(first, "audit_logs");
        String change = "{\"severity\":\"CRITICAL\",\"alertDescription\":\"Fictional revised alert.\"}";
        jdbc.execute("ALTER TABLE " + auditTable + " ADD CONSTRAINT test_deny_alert_update"
            + " CHECK (entity_type <> 'patient_medical_alert' OR operation <> 'UPDATE') NOT VALID");
        try
        {
            assertError(browser.write("PATCH", path(patient, alert), change, true), 500, "UNAVAILABLE");
            assertEquals(before, alertState(first, alert));
            assertEquals(0L, auditCount(first, alert));
        } finally
        {
            jdbc.execute("ALTER TABLE " + auditTable + " DROP CONSTRAINT test_deny_alert_update");
        }
        JsonNode updated = response(browser.write("PATCH", path(patient, alert), change, true), 200);
        assertEquals("CRITICAL", updated.get("severity").asString());
        assertEquals("Fictional revised alert.", updated.get("alertDescription").asString());
        assertAudit(first, alert, "UPDATE", writer);
    }

    private void fixtureAlert(TestFixtures.CabinetFixture tenant, UUID patient, UUID alert, String severity,
                              boolean active, Instant created, String description)
    {
        jdbc.update("INSERT INTO " + table(tenant, "patient_medical_alerts")
            + " (id, patient_id, alert_type, alert_code, alert_description, severity, effective_from, effective_until,"
            + " is_active, created_at, created_by, updated_at)"
            + " VALUES (?, ?, 'PRECAUTION', 'FIXTURE-01', ?, ?, ?, ?, ?, ?, ?, ?)",
            alert, patient, description, severity, Timestamp.from(START), Timestamp.from(END), active,
            Timestamp.from(created), tenant == first ? owner : otherOwner, Timestamp.from(created));
    }

    private UUID patient(TestFixtures.CabinetFixture tenant)
    {
        UUID id = UUID.randomUUID();
        fixturePatient(tenant, tenant.cabinetId(), id);
        return id;
    }

    private void fixturePatient(TestFixtures.CabinetFixture tenant, UUID cabinet, UUID patient)
    {
        jdbc.update("INSERT INTO " + table(tenant, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional', 'Patient', now(), now())", patient, cabinet, patient.toString());
    }

    private Map<String, Object> alertState(TestFixtures.CabinetFixture tenant, UUID alert)
    {
        return jdbc.queryForMap("SELECT xmin::text AS row_version, patient_id, alert_type, alert_code,"
            + " alert_description, severity, effective_from, effective_until, is_active, created_at, created_by,"
            + " updated_at FROM " + table(tenant, "patient_medical_alerts") + " WHERE id = ?", alert);
    }

    private long alertCount(TestFixtures.CabinetFixture tenant, UUID patient)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(tenant, "patient_medical_alerts")
            + " WHERE patient_id = ?", Long.class, patient);
    }

    private long auditCount(TestFixtures.CabinetFixture tenant, UUID alert)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(tenant, "audit_logs")
            + " WHERE entity_type = 'patient_medical_alert' AND entity_id = ?", Long.class, alert);
    }

    private void assertAudit(TestFixtures.CabinetFixture tenant, UUID alert, String operation, UUID actor)
    {
        Map<String, Object> event = jdbc.queryForMap("SELECT cabinet_id, user_id, previous_values, new_values,"
            + " changed_fields, metadata FROM " + table(tenant, "audit_logs")
            + " WHERE entity_type = 'patient_medical_alert' AND entity_id = ? AND operation = ?", alert, operation);
        assertEquals(tenant.cabinetId(), event.get("cabinet_id"));
        assertEquals(actor, event.get("user_id"));
        for (String field : List.of("previous_values", "new_values", "changed_fields", "metadata"))
        {
            assertNull(event.get(field));
        }
    }

    private void grant(UUID account, String permission)
    {
        jdbc.update("INSERT INTO " + platformTable("membership_permissions")
            + " (id, membership_id, permission_code, granted_at) SELECT ?, id, ?, now() FROM "
            + platformTable("cabinet_memberships") + " WHERE cabinet_id = ? AND user_id = ?",
            UUID.randomUUID(), permission, first.cabinetId(), account);
    }

    private UUID account(String hash)
    {
        UUID id = TestFixtures.createUser(jdbc, PLATFORM.schema());
        jdbc.update("UPDATE " + platformTable("users") + " SET password_hash = ? WHERE id = ?", hash, id);
        return id;
    }

    private Browser login(UUID account) throws Exception
    {
        Browser browser = new Browser(port);
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        assertEquals(200, browser.login(account).statusCode());
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        return browser;
    }

    private static Map<String, Object> createFields(String type, String severity)
    {
        return Map.of("alertType", type, "severity", severity, "alertDescription", DESCRIPTION,
            "effectiveFrom", START_INPUT);
    }

    private static String json(Map<String, ?> fields)
    {
        return JSON.writeValueAsString(fields);
    }

    private static UUID id(JsonNode alert)
    {
        return UUID.fromString(alert.get("id").asString());
    }

    private static Instant timestamp(JsonNode alert, String field)
    {
        return Instant.parse(alert.get(field).asString());
    }

    private static JsonNode response(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    private static void assertError(HttpResponse<String> response, int status, String code)
    {
        assertEquals(code, response(response, status).get("code").asString());
        assertFalse(response.body().contains("test_deny_alert_"));
        assertFalse(response.body().contains("Fictional"));
    }

    private static void assertIds(JsonNode alerts, List<UUID> expected)
    {
        assertTrue(alerts.isArray());
        assertEquals(expected.size(), alerts.size());
        for (int index = 0; index < expected.size(); index++)
        {
            assertEquals(expected.get(index), id(alerts.get(index)));
        }
    }

    private static String path(UUID patient)
    {
        return "/api/patients/" + patient + "/medical-alerts";
    }

    private static String path(UUID patient, UUID alert)
    {
        return path(patient) + "/" + alert;
    }

    private static String table(TestFixtures.CabinetFixture tenant, String name)
    {
        return OwnedTestDatabase.identifier(tenant.schemaName()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static String platformTable(String name)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(name);
    }

    /** Cookie-backed client exercising the real HTTP session and CSRF filters. */
    private static final class Browser
    {
        /** Application's random server port. */
        private final int port;
        /** Session and CSRF cookies. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** Real HTTP client. */
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private Browser(int port)
        {
            this.port = port;
        }

        HttpResponse<String> get(String path) throws Exception
        {
            return send(request(path).GET());
        }

        HttpResponse<String> login(UUID account) throws Exception
        {
            String form = "username=" + account + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            return send(request("/api/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-XSRF-TOKEN", csrf()).POST(HttpRequest.BodyPublishers.ofString(form)));
        }

        HttpResponse<String> write(String method, String path, String body, boolean useCsrf) throws Exception
        {
            var request = request(path).header("Content-Type", "application/json");
            if (useCsrf)
            {
                request.header("X-XSRF-TOKEN", csrf());
            }
            return send(request.method(method, HttpRequest.BodyPublishers.ofString(body)));
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }

        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception
        {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        private String csrf()
        {
            return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> cookie.getName().equals("XSRF-TOKEN"))
                .map(HttpCookie::getValue).findFirst().orElseThrow();
        }
    }
}

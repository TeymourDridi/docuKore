package com.docukore.cabinet.patient.medical;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Allergy contracts across real HTTP, session authorization and tenant PostgreSQL. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PatientAllergyHttpIntegrationTest extends SharedSpringBootTest
{
    /** Isolated platform fixtures. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("allergy_platform");
    /** JSON response codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional login fixture. */
    private static final String PASSWORD = "Fictional-allergy-test-passphrase!";
    /** Minimal valid request, including recorded allergy with unknown severity. */
    private static final String CREATE = """
        {"allergenType":"DRUG","allergenName":" Fictional allergen ","reactionSeverity":"UNKNOWN"}
        """;
    /** Test runtime pool, closed before fixture teardown. */
    private final HikariDataSource dataSource;
    /** Class-owned cabinet schemas. */
    private final OwnedTestDatabase.Scope resources;
    /** Fixture-owner database connection. */
    private final JdbcTemplate jdbc = PLATFORM.jdbc();
    /** Encoder for the fictional user. */
    private final PasswordEncoder passwords;
    /** Actual server port. */
    private final int port;
    /** Cabinet owner. */
    private UUID owner;
    /** Secretary with read-only access. */
    private UUID reader;
    /** Primary cabinet. */
    private TestFixtures.CabinetFixture first;
    /** Independent cabinet. */
    private TestFixtures.CabinetFixture second;

    PatientAllergyHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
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
        reader = account();
        UUID otherOwner = TestFixtures.createUser(jdbc, PLATFORM.schema());
        first = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        second = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), otherOwner, resources);
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), owner, "OWNER", "DOCTOR");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), reader, "MEMBER", "SECRETARY");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), second.cabinetId(), otherOwner, "OWNER", "DOCTOR");
        jdbc.update("INSERT INTO " + platformTable("membership_permissions")
            + " (id, membership_id, permission_code, granted_at) SELECT ?, id, 'READ', now() FROM "
            + platformTable("cabinet_memberships") + " WHERE cabinet_id = ? AND user_id = ?",
            UUID.randomUUID(), first.cabinetId(), reader);
    }

    @AfterAll
    void removeOnlyOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }

    @ParameterizedTest
    @CsvSource({"DRUG,UNKNOWN", "FOOD,MILD", "ENVIRONMENTAL,MODERATE", "OTHER,SEVERE", "DRUG,LIFE_THREATENING"})
    void createsEveryAllergyCategoryAndSeverityWithoutInventingVerification(String type, String severity)
        throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        JsonNode allergy = response(browser.write("POST", path(patient), JSON.writeValueAsString(Map.of(
            "allergenType", type, "allergenName", "  Fictional allergen  ", "reactionSeverity", severity))), 201);
        assertEquals(patient.toString(), allergy.get("patientId").asString());
        assertEquals(type, allergy.get("allergenType").asString());
        assertEquals("Fictional allergen", allergy.get("allergenName").asString());
        assertEquals(severity, allergy.get("reactionSeverity").asString());
        assertTrue(allergy.get("isActive").asBoolean());
        for (String key : List.of("onsetDate", "notes", "reactionDescription", "verifiedBy", "verifiedAt"))
        {
            assertTrue(allergy.get(key).isNull());
        }
        assertEquals(allergy.get("createdAt"), allergy.get("updatedAt"));
        UUID id = id(allergy);
        assertEquals(owner, state(id).get("created_by"));
        assertAudit(id, "CREATE");
        assertEquals(allergy, response(browser.get(path(patient)), 200).get(0));
    }

    @Test
    void preservesDateOnlyAndOptionalText() throws Exception
    {
        UUID patient = patient(first);
        JsonNode allergy = response(login(owner).write("POST", path(patient), """
            {"allergenType":"FOOD","allergenName":"Fictional","reactionSeverity":"UNKNOWN",
             "onsetDate":"2024-02-29","reactionDescription":"  reaction\\nsecond line  ","notes":" notes "}
            """), 201);
        assertEquals("2024-02-29", allergy.get("onsetDate").asString());
        assertEquals("  reaction\nsecond line  ", allergy.get("reactionDescription").asString());
        assertEquals(" notes ", allergy.get("notes").asString());
        assertEquals("2024-02-29", state(id(allergy)).get("onset_date").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"allergenType\":\"DRUG\",\"allergenName\":\"  \",\"reactionSeverity\":\"UNKNOWN\"}",
        "{\"allergenType\":\"DRUG\",\"allergenName\":\"a\"}",
        "{\"allergenType\":\"POLLEN\",\"allergenName\":\"a\",\"reactionSeverity\":\"UNKNOWN\"}",
        "{\"allergenType\":\"DRUG\",\"allergenName\":\"a\",\"reactionSeverity\":\"CRITICAL\"}",
        "{\"allergenType\":\"DRUG\",\"allergenName\":\"a\",\"reactionSeverity\":\"UNKNOWN\","
            + "\"onsetDate\":\"2024-02-30\"}"
    })
    void rejectsInvalidCreationWithoutPersisting(String payload) throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        assertError(browser.write("POST", path(patient), payload), 400, "INVALID_INPUT");
        assertEquals(0, response(browser.get(path(patient)), 200).size());
    }

    @Test
    void rejectsNonbreakingSpaceOnlyNamesOnCreateAndPatchWithoutWriting() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        String endpoint = path(patient);
        String name = "  ";
        long createsBefore = jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_type = 'patient_allergy' AND operation = 'CREATE'", Long.class);
        String payload = JSON.writeValueAsString(Map.of(
            "allergenType", "FOOD", "allergenName", name, "reactionSeverity", "UNKNOWN"));
        JsonNode invalidCreate = response(browser.write("POST", endpoint, payload), 400);
        assertEquals("INVALID_INPUT", invalidCreate.get("code").asString());
        assertTrue(invalidCreate.get("fieldErrors").has("allergenName"));
        assertEquals(createsBefore, jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_type = 'patient_allergy' AND operation = 'CREATE'", Long.class));
        assertEquals(0, response(browser.get(endpoint), 200).size());

        UUID id = id(response(browser.write("POST", endpoint, CREATE), 201));
        Map<String, Object> before = state(id);
        JsonNode invalidPatch = response(browser.write("PATCH", endpoint + "/" + id,
            JSON.writeValueAsString(Map.of("allergenName", name, "isActive", false))), 400);
        assertEquals("INVALID_INPUT", invalidPatch.get("code").asString());
        assertTrue(invalidPatch.get("fieldErrors").has("allergenName"));
        assertEquals(before, state(id));
        assertEquals(0L, updateCount(id));
    }

    @Test
    void listsOnlyPatientRecordsActiveFirstThenNewestWithStableTies() throws Exception
    {
        UUID patient = patient(first);
        UUID sibling = patient(first);
        Browser browser = login(owner);
        JsonNode empty = response(browser.get(path(patient)), 200);
        assertTrue(empty.isArray());
        assertEquals(0, empty.size());
        UUID low = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
        UUID high = UUID.fromString("00000000-0000-0000-0000-0000000000a2");
        UUID newer = UUID.randomUUID();
        UUID inactive = UUID.randomUUID();
        fixture(patient, high, true, "2024-02-01T12:00:00Z");
        fixture(patient, low, true, "2024-02-01T12:00:00Z");
        fixture(patient, newer, true, "2024-03-01T12:00:00Z");
        fixture(patient, inactive, false, "2024-04-01T12:00:00Z");
        fixture(sibling, UUID.randomUUID(), true, "2024-05-01T12:00:00Z");

        JsonNode result = response(browser.get(path(patient)), 200);
        assertEquals(4, result.size());
        assertEquals(List.of(newer, low, high, inactive),
            List.of(id(result.get(0)), id(result.get(1)), id(result.get(2)), id(result.get(3))));
        assertEquals("UNKNOWN", result.get(0).get("reactionSeverity").asString());
        assertEquals(false, result.get(3).get("isActive").asBoolean());
    }

    @Test
    void patchUpdatesAllMutableFieldsAndPreservesCreationAndVerification() throws Exception
    {
        UUID patient = patient(first);
        UUID id = UUID.randomUUID();
        fixture(patient, id, true, "2024-02-01T12:00:00Z");
        jdbc.update("UPDATE " + table(first, "patient_allergies") + " SET verified_by = ?, verified_at = created_at"
            + " WHERE id = ?", reader, id);
        Map<String, Object> before = state(id);
        Browser browser = login(owner);
        String endpoint = path(patient) + "/" + id;
        JsonNode changed = response(browser.write("PATCH", endpoint, """
            {"allergenType":"OTHER","allergenName":" Fictional replacement ","reactionSeverity":"MILD",
             "reactionDescription":" Fictional reaction ","onsetDate":"2023-01-02","notes":" Fictional note ",
             "isActive":false}
            """), 200);
        assertEquals("OTHER", changed.get("allergenType").asString());
        assertEquals("Fictional replacement", changed.get("allergenName").asString());
        assertEquals("MILD", changed.get("reactionSeverity").asString());
        assertEquals(" Fictional reaction ", changed.get("reactionDescription").asString());
        assertEquals("2023-01-02", changed.get("onsetDate").asString());
        assertEquals(" Fictional note ", changed.get("notes").asString());
        assertEquals(false, changed.get("isActive").asBoolean());
        assertEquals(reader.toString(), changed.get("verifiedBy").asString());
        assertEquals("2024-02-01T12:00:00Z", changed.get("verifiedAt").asString());
        assertTrue(Instant.parse(changed.get("updatedAt").asString()).isAfter(
            Instant.parse(changed.get("createdAt").asString())));
        assertAudit(id, "UPDATE");

        JsonNode cleared = response(browser.write("PATCH", endpoint,
            "{\"reactionDescription\":null,\"onsetDate\":null,\"notes\":null,\"isActive\":true}"), 200);
        for (String key : List.of("reactionDescription", "onsetDate", "notes"))
        {
            assertTrue(cleared.get(key).isNull());
        }
        assertTrue(cleared.get("isActive").asBoolean());
        for (String key : List.of("allergenType", "allergenName", "reactionSeverity", "createdAt", "verifiedAt"))
        {
            assertEquals(changed.get(key), cleared.get(key));
        }
        Map<String, Object> after = state(id);
        for (String key : List.of("patient_id", "created_by", "created_at", "verified_by", "verified_at"))
        {
            assertEquals(before.get(key), after.get(key));
        }
        assertEquals(cleared, response(browser.get(path(patient)), 200).get(0));
    }

    @Test
    void noOpAndInvalidPatchesLeaveTheRecordAndAuditUnchanged() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        JsonNode created = response(browser.write("POST", path(patient), CREATE), 201);
        UUID id = id(created);
        Map<String, Object> before = state(id);
        String endpoint = path(patient) + "/" + id;
        assertEquals(created, response(browser.write("PATCH", endpoint, "{}"), 200));
        assertEquals(created, response(browser.write("PATCH", endpoint,
            "{\"allergenName\":\" Fictional allergen \",\"notes\":null,\"isActive\":true}"), 200));
        for (String key : List.of("allergenType", "allergenName", "reactionSeverity", "isActive"))
        {
            assertError(browser.write("PATCH", endpoint, "{\"" + key + "\":null}"), 400, "INVALID_INPUT");
        }
        assertEquals(before, state(id));
        assertEquals(0L, updateCount(id));
    }

    @Test
    void rejectsUnknownPatientAndAllergyAndDoesNotCrossPatientOrCabinetBoundaries() throws Exception
    {
        UUID patient = patient(first);
        UUID sibling = patient(first);
        UUID foreign = patient(second);
        Browser browser = login(owner);
        UUID allergy = id(response(browser.write("POST", path(patient), CREATE), 201));
        for (UUID missing : List.of(UUID.randomUUID(), foreign))
        {
            assertError(browser.get(path(missing)), 404, "PATIENT_NOT_FOUND");
            assertError(browser.write("POST", path(missing), CREATE), 404, "PATIENT_NOT_FOUND");
            assertError(browser.write("PATCH", path(missing) + "/" + allergy, "{}"), 404, "PATIENT_NOT_FOUND");
        }
        assertError(browser.write("PATCH", path(sibling) + "/" + allergy, "{}"), 404, "PATIENT_ALLERGY_NOT_FOUND");
        assertError(browser.write("PATCH", path(patient) + "/" + UUID.randomUUID(), "{}"), 404,
            "PATIENT_ALLERGY_NOT_FOUND");
        assertEquals(0L, updateCount(allergy));
    }

    @Test
    void usesExistingReadWritePermissions() throws Exception
    {
        UUID patient = patient(first);
        String endpoint = path(patient);
        assertError(new Browser(port).get(endpoint), 401, "AUTHENTICATION_FAILED");
        Browser readOnly = login(reader);
        response(readOnly.get(endpoint), 200);
        assertError(readOnly.write("POST", endpoint, CREATE), 403, "ACCESS_DENIED");
        assertError(readOnly.write("PATCH", endpoint + "/" + UUID.randomUUID(), "{}"), 403, "ACCESS_DENIED");
    }

    @Test
    void auditFailureRollsBackCreatesAndUpdates() throws Exception
    {
        UUID patient = patient(first);
        UUID existing = UUID.randomUUID();
        fixture(patient, existing, true, "2024-02-01T12:00:00Z");
        Map<String, Object> before = state(existing);
        Browser browser = login(owner);
        String audits = table(first, "audit_logs");
        jdbc.execute("ALTER TABLE " + audits + " ADD CONSTRAINT deny_allergy_write"
            + " CHECK (entity_type <> 'patient_allergy') NOT VALID");
        try
        {
            assertError(browser.write("POST", path(patient), CREATE), 500, "UNAVAILABLE");
            assertError(browser.write("PATCH", path(patient) + "/" + existing, "{\"isActive\":false}"), 500,
                "UNAVAILABLE");
            assertEquals(1, response(browser.get(path(patient)), 200).size());
            assertEquals(before, state(existing));
            assertEquals(0L, updateCount(existing));
        } finally
        {
            jdbc.execute("ALTER TABLE " + audits + " DROP CONSTRAINT deny_allergy_write");
        }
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
            + " VALUES (?, ?, ?, 'Fictional', 'Patient', now(), now())", id, tenant.cabinetId(), id.toString());
        return id;
    }

    private void fixture(UUID patient, UUID id, boolean active, String timestamp)
    {
        Timestamp time = Timestamp.from(Instant.parse(timestamp));
        jdbc.update("INSERT INTO " + table(first, "patient_allergies")
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, is_active, created_at,"
            + " updated_at, created_by) VALUES (?, ?, 'DRUG', 'Fictional', 'UNKNOWN', ?, ?, ?, ?)",
            id, patient, active, time, time, owner);
    }

    private Map<String, Object> state(UUID id)
    {
        return jdbc.queryForMap("SELECT * FROM " + table(first, "patient_allergies") + " WHERE id = ?", id);
    }

    private void assertAudit(UUID id, String operation)
    {
        Map<String, Object> audit = jdbc.queryForMap("SELECT cabinet_id, user_id, previous_values, new_values,"
            + " changed_fields, metadata FROM " + table(first, "audit_logs")
            + " WHERE entity_type = 'patient_allergy' AND entity_id = ? AND operation = ?", id, operation);
        assertEquals(owner, audit.get("user_id"));
        assertEquals(first.cabinetId(), audit.get("cabinet_id"));
        for (String key : List.of("previous_values", "new_values", "changed_fields", "metadata"))
        {
            assertNull(audit.get(key));
        }
    }

    private long updateCount(UUID id)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_type = 'patient_allergy' AND entity_id = ? AND operation = 'UPDATE'", Long.class, id);
    }

    private Browser login(UUID account) throws Exception
    {
        Browser browser = new Browser(port);
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        assertEquals(200, browser.login(account).statusCode());
        assertEquals(204, browser.get("/api/auth/csrf").statusCode());
        return browser;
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
    }

    private static UUID id(JsonNode response)
    {
        return UUID.fromString(response.get("id").asString());
    }

    private static String path(UUID patient)
    {
        return "/api/patients/" + patient + "/allergies";
    }

    private static String table(TestFixtures.CabinetFixture tenant, String name)
    {
        return OwnedTestDatabase.identifier(tenant.schemaName()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static String platformTable(String name)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(name);
    }

    /** Cookie-backed client for the real session and CSRF filters. */
    private static final class Browser
    {
        /** Application server port. */
        private final int port;
        /** Stores session and CSRF cookies. */
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        /** HTTP transport. */
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        private Browser(int port)
        {
            this.port = port;
        }

        private HttpResponse<String> get(String path) throws Exception
        {
            return client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        private HttpResponse<String> login(UUID account) throws Exception
        {
            String body = "username=" + account + "&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8);
            return send("POST", "/api/auth/login", "application/x-www-form-urlencoded", body);
        }

        private HttpResponse<String> write(String method, String path, String body) throws Exception
        {
            return send(method, path, "application/json", body);
        }

        private HttpResponse<String> send(String method, String path, String type, String body) throws Exception
        {
            String csrf = cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> "XSRF-TOKEN".equals(cookie.getName())).map(HttpCookie::getValue).findFirst()
                .orElseThrow();
            return client.send(request(path).header("Content-Type", type).header("X-XSRF-TOKEN", csrf)
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }
    }
}

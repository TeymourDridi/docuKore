package com.docukore.cabinet.patient.medical;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Chronic-condition and name-suggestion contracts over real HTTP and tenant PostgreSQL. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PatientChronicConditionHttpIntegrationTest extends SharedSpringBootTest
{
    /** Isolated platform fixtures. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("condition_platform");
    /** JSON response codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional login fixture. */
    private static final String PASSWORD = "Fictional-condition-test-passphrase!";
    /** Minimal valid fictional condition. */
    private static final String CREATE = "{\"conditionName\":\"Fictional condition\"}";
    /** Patient-independent condition name suggestions. */
    private static final String CONDITION_NAMES = "/api/patients/condition-name-suggestions";
    /** Patient-independent allergy name suggestions. */
    private static final String ALLERGY_NAMES = "/api/patients/allergy-name-suggestions";
    /** Test runtime pool, closed before fixture teardown. */
    private final HikariDataSource dataSource;
    /** Class-owned cabinet schemas. */
    private final OwnedTestDatabase.Scope resources;
    /** Fixture-owner connection. */
    private final JdbcTemplate jdbc = PLATFORM.jdbc();
    /** Encoder for the fictional users. */
    private final PasswordEncoder passwords;
    /** Actual server port. */
    private final int port;
    /** Primary cabinet owner. */
    private UUID owner;
    /** Independent cabinet owner. */
    private UUID otherOwner;
    /** Secretary with the explicit READ permission. */
    private UUID reader;
    /** Secretary without patient permissions. */
    private UUID withoutRead;
    /** Primary cabinet. */
    private TestFixtures.CabinetFixture first;
    /** Independent cabinet. */
    private TestFixtures.CabinetFixture second;

    PatientChronicConditionHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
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
        otherOwner = account();
        reader = account();
        withoutRead = account();
        first = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        second = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), otherOwner, resources);
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), owner, "OWNER", "DOCTOR");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), second.cabinetId(), otherOwner, "OWNER", "DOCTOR");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), reader, "MEMBER", "SECRETARY");
        TestFixtures.createMembership(jdbc, PLATFORM.schema(), first.cabinetId(), withoutRead, "MEMBER", "SECRETARY");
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

    @Test
    void createsListsAndPatchesACondition() throws Exception
    {
        UUID patient = patient(first);
        String endpoint = path(patient);
        Browser browser = login(owner);
        JsonNode empty = response(browser.get(endpoint), 200);
        assertTrue(empty.isArray());
        assertEquals(0, empty.size());
        assertValueFreeAudit(patient, "medical_record", "VIEW", owner);

        JsonNode created = response(browser.write("POST", endpoint, """
            {"conditionName":"  Fictional baseline condition  ","note":"Fictional history"}
            """), 201);
        UUID condition = id(created);
        assertEquals(patient.toString(), created.get("patientId").asString());
        assertEquals("Fictional baseline condition", created.get("conditionName").asString());
        assertEquals("Fictional history", created.get("note").asString());
        assertTrue(created.get("isActive").asBoolean());
        Instant createdAt = Instant.parse(created.get("createdAt").asString());
        assertEquals(created.get("createdAt"), created.get("updatedAt"));
        assertValueFreeAudit(condition, "patient_condition", "CREATE", owner);

        JsonNode changed = response(browser.write("PATCH", endpoint + "/" + condition, """
            {"conditionName":"  Fictional renamed condition  ","isActive":false}
            """), 200);
        assertEquals(condition, id(changed));
        assertEquals(created.get("patientId"), changed.get("patientId"));
        assertEquals(created.get("createdAt"), changed.get("createdAt"));
        assertEquals("Fictional renamed condition", changed.get("conditionName").asString());
        assertEquals("Fictional history", changed.get("note").asString());
        assertFalse(changed.get("isActive").asBoolean());
        assertTrue(Instant.parse(changed.get("updatedAt").asString()).isAfter(createdAt));
        assertValueFreeAudit(condition, "patient_condition", "UPDATE", owner);

        JsonNode cleared = response(browser.write("PATCH", endpoint + "/" + condition, "{\"note\":null}"), 200);
        assertTrue(cleared.get("note").isNull());
        assertEquals(changed.get("conditionName"), cleared.get("conditionName"));
        assertFalse(cleared.get("isActive").asBoolean());
        JsonNode listed = response(browser.get(endpoint), 200);
        assertTrue(listed.isArray());
        assertEquals(1, listed.size());
        assertEquals(cleared, listed.get(0));
    }

    @Test
    void rejectsInvalidCreateAndAcceptsMaximumFieldLengths() throws Exception
    {
        UUID patient = patient(first);
        String endpoint = path(patient);
        Browser browser = login(owner);
        for (String invalid : List.of("{}", "{\"conditionName\":null}", "{\"conditionName\":\"  \"}",
            JSON.writeValueAsString(Map.of("conditionName", "x".repeat(256)))))
        {
            assertError(browser.write("POST", endpoint, invalid), 400, "INVALID_INPUT");
        }
        JsonNode invalidNote = response(browser.write("POST", endpoint,
            JSON.writeValueAsString(Map.of("conditionName", "Fictional", "note", "n".repeat(501)))), 400);
        assertEquals("INVALID_INPUT", invalidNote.get("code").asString());
        assertEquals("Enter valid note text of at most 500 characters.",
            invalidNote.get("fieldErrors").get("note").asString());
        assertEquals(0, response(browser.get(endpoint), 200).size());

        String name = "x".repeat(255);
        String note = "n".repeat(500);
        JsonNode created = response(browser.write("POST", endpoint, JSON.writeValueAsString(Map.of(
            "conditionName", name, "note", note))), 201);
        assertEquals(name, created.get("conditionName").asString());
        assertEquals(note, created.get("note").asString());
    }

    @Test
    void rejectsMixedUnicodeSpaceOnlyNamesOnCreateAndPatchWithoutWriting() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        String endpoint = path(patient);
        String name = " \t  \n";
        long auditsBeforeCreate = auditCount(first);
        JsonNode invalidCreate = response(browser.write("POST", endpoint,
            JSON.writeValueAsString(Map.of("conditionName", name))), 400);
        assertEquals("INVALID_INPUT", invalidCreate.get("code").asString());
        assertTrue(invalidCreate.get("fieldErrors").has("conditionName"));
        assertEquals(auditsBeforeCreate, auditCount(first));
        assertEquals(0, response(browser.get(endpoint), 200).size());

        JsonNode created = response(browser.write("POST", endpoint, CREATE), 201);
        UUID condition = id(created);
        JsonNode invalidPatch = response(browser.write("PATCH", endpoint + "/" + condition,
            JSON.writeValueAsString(Map.of("conditionName", name, "note", "Fictional unsaved note"))), 400);
        assertEquals("INVALID_INPUT", invalidPatch.get("code").asString());
        assertTrue(invalidPatch.get("fieldErrors").has("conditionName"));
        assertEquals(created, response(browser.get(endpoint), 200).get(0));
        assertEquals(0L, updates(condition));
    }

    @Test
    void leavesStateAndAuditUnchangedOnNoOpOrInvalidPatch() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        JsonNode created = response(browser.write("POST", path(patient), CREATE), 201);
        assertTrue(created.get("note").isNull());
        UUID condition = id(created);
        String endpoint = path(patient) + "/" + condition;
        assertEquals(created, response(browser.write("PATCH", endpoint, "{}"), 200));
        assertEquals(created, response(browser.write("PATCH", endpoint, """
            {"conditionName":" Fictional condition ","note":null,"isActive":true}
            """), 200));

        for (String invalid : List.of("{\"conditionName\":null}", "{\"isActive\":null}",
            "{\"conditionName\":\"  \"}", JSON.writeValueAsString(Map.of("conditionName", "x".repeat(256))),
            JSON.writeValueAsString(Map.of("conditionName", "Valid change", "note", "n".repeat(501)))))
        {
            assertError(browser.write("PATCH", endpoint, invalid), 400, "INVALID_INPUT");
        }
        assertEquals(created, response(browser.get(path(patient)), 200).get(0));
        assertEquals(0L, updates(condition));
    }

    @Test
    void rejectsUnknownAndForeignPatientsAndConditions() throws Exception
    {
        UUID patient = patient(first);
        UUID sibling = patient(first);
        UUID foreign = patient(second);
        Browser browser = login(owner);
        UUID condition = id(response(browser.write("POST", path(patient), CREATE), 201));
        UUID foreignCondition = id(response(login(otherOwner).write("POST", path(foreign), CREATE), 201));

        for (UUID missing : List.of(UUID.randomUUID(), foreign))
        {
            assertError(browser.get(path(missing)), 404, "PATIENT_NOT_FOUND");
            assertError(browser.write("POST", path(missing), CREATE), 404, "PATIENT_NOT_FOUND");
            assertError(browser.write("PATCH", path(missing) + "/" + condition, "{}"), 404, "PATIENT_NOT_FOUND");
        }
        assertError(browser.write("PATCH", path(sibling) + "/" + condition, "{}"), 404,
            "PATIENT_CONDITION_NOT_FOUND");
        for (UUID missing : List.of(UUID.randomUUID(), foreignCondition))
        {
            assertError(browser.write("PATCH", path(patient) + "/" + missing, "{}"), 404,
                "PATIENT_CONDITION_NOT_FOUND");
        }
        assertEquals(0L, updates(condition));
    }

    @Test
    void enforcesReadAndWritePermissions() throws Exception
    {
        UUID patient = patient(first);
        String endpoint = path(patient);
        UUID condition = id(response(login(owner).write("POST", endpoint, CREATE), 201));
        Browser anonymous = new Browser(port);
        Browser denied = login(withoutRead);
        for (String path : List.of(endpoint, CONDITION_NAMES, ALLERGY_NAMES + "?type=DRUG"))
        {
            assertError(anonymous.get(path), 401, "AUTHENTICATION_FAILED");
            assertError(denied.get(path), 403, "ACCESS_DENIED");
        }
        Browser readOnly = login(reader);
        assertEquals(condition, id(response(readOnly.get(endpoint), 200).get(0)));
        assertError(readOnly.write("POST", endpoint, CREATE), 403, "ACCESS_DENIED");
        assertError(readOnly.write("PATCH", endpoint + "/" + condition, "{\"isActive\":false}"), 403, "ACCESS_DENIED");
    }

    @Test
    void auditWriteFailureRollsBackCreateAndPatch() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        String endpoint = path(patient);
        JsonNode existing = response(browser.write("POST", endpoint, CREATE), 201);
        UUID condition = id(existing);
        String audits = table(first, "audit_logs");
        jdbc.execute("ALTER TABLE " + audits + " ADD CONSTRAINT deny_condition_write"
            + " CHECK (entity_type <> 'patient_condition') NOT VALID");
        try
        {
            assertError(browser.write("POST", endpoint, "{\"conditionName\":\"Second fictional condition\"}"), 500,
                "UNAVAILABLE");
            assertError(browser.write("PATCH", endpoint + "/" + condition, "{\"isActive\":false}"), 500,
                "UNAVAILABLE");
            JsonNode listed = response(browser.get(endpoint), 200);
            assertEquals(1, listed.size());
            assertEquals(existing, listed.get(0));
            assertEquals(0L, updates(condition));
        } finally
        {
            jdbc.execute("ALTER TABLE " + audits + " DROP CONSTRAINT deny_condition_write");
        }
    }

    @Test
    void suggestsOnlyNamesSavedInTheAuthorizedCabinetWithoutAuditingSearches() throws Exception
    {
        UUID primaryPatient = patient(first);
        UUID otherPatient = patient(second);
        Browser primary = login(owner);
        Browser secondary = login(otherOwner);
        Browser readOnly = login(reader);
        UUID inactive = createCondition(primary, primaryPatient, "Fictional cabinet clover A");
        response(primary.write("PATCH", path(primaryPatient) + "/" + inactive, "{\"isActive\":false}"), 200);
        createCondition(secondary, otherPatient, "Fictional cabinet clover B");

        String allergyPath = "/api/patients/" + primaryPatient + "/allergies";
        UUID inactiveAllergy = createAllergy(primary, primaryPatient, "DRUG", "Fictional cabinet clover medicine A");
        response(primary.write("PATCH", allergyPath + "/" + inactiveAllergy, "{\"isActive\":false}"), 200);
        createAllergy(primary, primaryPatient, "FOOD", "Fictional cabinet clover food");
        createAllergy(secondary, otherPatient, "DRUG", "Fictional cabinet clover medicine B");

        String query = "q=" + encode("cAbInEt ClOvEr");
        String conditions = CONDITION_NAMES + "?" + query;
        String allergies = ALLERGY_NAMES + "?type=DRUG&" + query;
        long primaryAudits = auditCount(first);
        long secondaryAudits = auditCount(second);
        assertEquals(List.of("Fictional cabinet clover A"), names(readOnly, conditions));
        assertEquals(List.of("Fictional cabinet clover B"), names(secondary, conditions));
        assertEquals(List.of("Fictional cabinet clover medicine A"), names(readOnly, allergies));
        assertEquals(List.of("Fictional cabinet clover medicine B"), names(secondary, allergies));
        assertEquals(List.of("Fictional cabinet clover food"), names(primary, ALLERGY_NAMES + "?type=FOOD&" + query));
        assertTrue(names(secondary, ALLERGY_NAMES + "?type=FOOD&" + query).isEmpty());
        assertEquals(primaryAudits, auditCount(first));
        assertEquals(secondaryAudits, auditCount(second));
    }

    @Test
    void ranksConditionSuggestionsAndDeduplicatesIgnoringCase() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        String exact = "Fictional ranked term";
        String prefixFirst = "Fictional ranked term Alpha";
        String prefixLast = "Fictional ranked term Zulu";
        String substring = "A Fictional ranked term Beta";
        for (String name : List.of(substring, prefixLast, prefixFirst, exact))
        {
            createCondition(browser, patient, name);
        }
        createCondition(browser, patient(first), exact.toUpperCase(Locale.ROOT));

        List<String> ranked = names(browser, CONDITION_NAMES + "?q=" + encode("fIcTiOnAl RaNkEd TeRm"));
        assertEquals(4, ranked.size());
        assertTrue(exact.equalsIgnoreCase(ranked.getFirst()));
        assertEquals(List.of(prefixFirst, prefixLast, substring), ranked.subList(1, ranked.size()));
    }

    @Test
    void searchesLiterallyAndCapsConditionSuggestionsAtEight() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        createCondition(browser, patient, "Fictional metric %_ marker");
        createCondition(browser, patient, "Fictional metric XX marker");
        assertEquals(List.of("Fictional metric %_ marker"), names(browser, CONDITION_NAMES + "?q=" + encode("%_")));
        assertTrue(names(browser, CONDITION_NAMES + "?q=" + encode("Fictional missing term")).isEmpty());

        for (int i = 8; i >= 0; i--)
        {
            createCondition(browser, patient, "Fictional capped name " + i);
        }
        assertEquals(List.of("Fictional capped name 0", "Fictional capped name 1", "Fictional capped name 2",
            "Fictional capped name 3", "Fictional capped name 4", "Fictional capped name 5",
            "Fictional capped name 6", "Fictional capped name 7"),
            names(browser, CONDITION_NAMES + "?q=" + encode("CAPPED NAME")));
    }

    @Test
    void localizesBuiltInConditionSuggestionsAndDefaultsToEnglish() throws Exception
    {
        Browser browser = login(owner);
        String englishQuery = CONDITION_NAMES + "?q=Asthma";
        List<String> defaultLanguage = names(browser, englishQuery);
        assertEquals("Asthma", defaultLanguage.getFirst());
        assertEquals(defaultLanguage, names(browser, englishQuery + "&lang=en"));
        assertEquals("Asthme", names(browser, CONDITION_NAMES + "?q=Asthme&lang=fr").getFirst());
        assertEquals("الربو", names(browser, CONDITION_NAMES + "?q=" + encode("الربو") + "&lang=ar").getFirst());
    }

    @Test
    void prefersSavedNamesOverBuiltInsWhenMatchQualityIsEqual() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        createCondition(browser, patient, "Asthma Zulu fictional term");

        List<String> prefixMatches = names(browser, CONDITION_NAMES + "?q=asthm");
        assertEquals("Asthma Zulu fictional term", prefixMatches.getFirst());
        assertTrue(prefixMatches.contains("Asthma"));
        assertEquals("Asthma", names(browser, CONDITION_NAMES + "?q=asthma").getFirst());

        Browser secondary = login(otherOwner);
        createCondition(secondary, patient(second), "B Fictional saved term");
        assertEquals("B Fictional saved term", names(secondary, CONDITION_NAMES + "?q=").getFirst());
    }

    @Test
    void rejectsInvalidSuggestionParameters() throws Exception
    {
        Browser browser = login(owner);
        assertError(browser.get(ALLERGY_NAMES + "?q="), 400, "INVALID_INPUT");
        assertError(browser.get(ALLERGY_NAMES + "?type=POLLEN&q="), 400, "INVALID_INPUT");
        for (String invalid : List.of("lang=", "lang=de"))
        {
            assertError(browser.get(CONDITION_NAMES + "?q=&" + invalid), 400, "INVALID_INPUT");
            assertError(browser.get(ALLERGY_NAMES + "?type=DRUG&q=&" + invalid), 400, "INVALID_INPUT");
        }
    }

    private UUID createCondition(Browser browser, UUID patient, String name) throws Exception
    {
        return id(response(browser.write("POST", path(patient),
            JSON.writeValueAsString(Map.of("conditionName", name))), 201));
    }

    private UUID createAllergy(Browser browser, UUID patient, String type, String name) throws Exception
    {
        return id(response(browser.write("POST", "/api/patients/" + patient + "/allergies",
            JSON.writeValueAsString(Map.of("allergenType", type, "allergenName", name, "reactionSeverity", "UNKNOWN"))),
            201));
    }

    private List<String> names(Browser browser, String path) throws Exception
    {
        JsonNode array = response(browser.get(path), 200);
        assertTrue(array.isArray());
        assertTrue(array.size() <= 8);
        List<String> result = new ArrayList<>();
        for (JsonNode name : array)
        {
            assertTrue(name.isString());
            result.add(name.asString());
        }
        return result;
    }

    private void assertValueFreeAudit(UUID entity, String type, String operation, UUID actor)
    {
        Map<String, Object> audit = jdbc.queryForMap("SELECT cabinet_id, user_id, previous_values, new_values,"
            + " changed_fields, metadata FROM " + table(first, "audit_logs")
            + " WHERE entity_type = ? AND entity_id = ? AND operation = ?", type, entity, operation);
        assertEquals(first.cabinetId(), audit.get("cabinet_id"));
        assertEquals(actor, audit.get("user_id"));
        for (String key : List.of("previous_values", "new_values", "changed_fields", "metadata"))
        {
            assertNull(audit.get(key));
        }
    }

    private long updates(UUID condition)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(first, "audit_logs")
            + " WHERE entity_type = 'patient_condition' AND entity_id = ? AND operation = 'UPDATE'", Long.class,
            condition);
    }

    private long auditCount(TestFixtures.CabinetFixture cabinet)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, "audit_logs"), Long.class);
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

    private static String encode(String query)
    {
        return URLEncoder.encode(query, StandardCharsets.UTF_8);
    }

    private static UUID id(JsonNode response)
    {
        return UUID.fromString(response.get("id").asString());
    }

    private static String path(UUID patient)
    {
        return "/api/patients/" + patient + "/conditions";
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
            HttpRequest request = request(path).header("Content-Type", type).header("X-XSRF-TOKEN", csrf)
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest.Builder request(String path)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        }
    }
}

package com.docukore.cabinet.consultation;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Consultation contracts across real HTTP, tenant sessions, and the restricted PostgreSQL role. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PatientConsultationHttpIntegrationTest extends SharedSpringBootTest
{
    /** Class-owned platform schema. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("consultation_platform");
    /** JSON response codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fictional login fixture, unrelated to installation credentials. */
    private static final String PASSWORD = "Fictional-consultation-test-passphrase!";
    /** Offset input distinct from the instant returned by the API. */
    private static final String VISIT = "2024-06-15T12:30:00.123456789+01:00";
    /** Expected microsecond timestamp as stored by PostgreSQL. */
    private static final Instant VISIT_INSTANT = Instant.parse("2024-06-15T11:30:00.123456Z");
    /** Allowed request containing only the required date. */
    private static final String DATE_ONLY = JSON.writeValueAsString(Map.of("consultationDate", VISIT));
    /** The test runtime pool is closed before schema cleanup. */
    private final HikariDataSource dataSource;
    /** Owned cabinet schemas tracked for exact cleanup. */
    private final OwnedTestDatabase.Scope resources;
    /** Independent connection as the fixture owner, not the HTTP runtime identity. */
    private final JdbcTemplate jdbc;
    /** Password encoder for session-login fixtures. */
    private final PasswordEncoder passwords;
    /** Actual HTTP server port. */
    private final int port;
    /** Owners in separate cabinets and staff with distinct explicit permissions. */
    private UUID owner;
    /** Second cabinet owner. */
    private UUID otherOwner;
    /** Secretary with explicit READ. */
    private UUID reader;
    /** Secretary with explicit READ_WRITE. */
    private UUID writer;
    /** Secretary without any grant. */
    private UUID ungranted;
    /** First cabinet. */
    private TestFixtures.CabinetFixture first;
    /** Independently provisioned second cabinet. */
    private TestFixtures.CabinetFixture second;

    PatientConsultationHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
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
    void createsAndReturnsPersistedConsultationAndValueFreeAuditWithoutChangingPatient() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        JsonNode before = response(browser.get("/api/patients/" + patient), 200);
        String note = "Fictional consultation note.\nSecond line. 📝";
        JsonNode body = response(browser.post(path(patient), JSON.writeValueAsString(Map.of(
            "consultationDate", VISIT, "note", "  " + note + "  ")), true), 201);
        assertEmptyClinicalFields(body);
        UUID id = UUID.fromString(body.get("id").asString());
        Map<String, Object> stored = jdbc.queryForMap("SELECT patient_id, consultation_date, note, created_at,"
            + " updated_at FROM " + table(first, "consultations") + " WHERE id = ?", id);
        assertEquals(patient.toString(), body.get("patientId").asString());
        assertEquals(patient, stored.get("patient_id"));
        assertEquals(note, body.get("note").asString());
        assertEquals(note, stored.get("note"));
        assertEquals(VISIT_INSTANT, timestamp(body, "consultationDate"));
        assertEquals(VISIT_INSTANT, ((Timestamp) stored.get("consultation_date")).toInstant());
        assertEquals(((Timestamp) stored.get("created_at")).toInstant(), timestamp(body, "createdAt"));
        assertEquals(((Timestamp) stored.get("updated_at")).toInstant(), timestamp(body, "updatedAt"));
        assertEquals(timestamp(body, "createdAt"), timestamp(body, "updatedAt"));
        assertTrue(timestamp(body, "createdAt").isAfter(VISIT_INSTANT));
        assertAudit(first, "consultation", id, "CREATE", owner);
        assertEquals(body, response(browser.get(path(patient)), 200).get("content").get(0));
        assertEquals(before, response(browser.get("/api/patients/" + patient), 200));
    }

    @Test
    void updatesConsultationAndReturnsPersistedValuesWithoutChangingPatient() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        Instant created = VISIT_INSTANT.plusSeconds(60);
        fixtureVisit(first, patient, visit, VISIT_INSTANT, created, "Fictional previous note.");
        Browser browser = login(owner);
        JsonNode before = response(browser.get("/api/patients/" + patient), 200);
        Instant updatedDate = Instant.parse("2024-06-18T12:45:00.987654Z");
        String note = "Fictional revised note.\nSecond line.";
        String input = JSON.writeValueAsString(Map.of(
            "consultationDate", "2024-06-18T14:45:00.987654321+02:00", "note", "  " + note + "  "));
        JsonNode body = response(browser.patch(path(patient, visit), input, true), 200);

        assertEmptyClinicalFields(body);
        assertEquals(visit.toString(), body.get("id").asString());
        assertEquals(patient.toString(), body.get("patientId").asString());
        assertEquals(updatedDate, timestamp(body, "consultationDate"));
        assertEquals(note, body.get("note").asString());
        assertEquals(created, timestamp(body, "createdAt"));
        Instant updated = timestamp(body, "updatedAt");
        assertTrue(updated.isAfter(created));
        Map<String, Object> stored = consultationState(first, visit);
        assertEquals(patient, stored.get("patient_id"));
        assertEquals(note, stored.get("note"));
        assertEquals(updatedDate, ((Timestamp) stored.get("consultation_date")).toInstant());
        assertEquals(created, ((Timestamp) stored.get("created_at")).toInstant());
        assertEquals(updated, ((Timestamp) stored.get("updated_at")).toInstant());
        assertEquals(body, response(browser.get(path(patient)), 200).get("content").get(0));
        assertEquals(before, response(browser.get("/api/patients/" + patient), 200));
        assertAudit(first, "consultation", visit, "UPDATE", owner);
    }

    @Test
    void structuredConsultationsRoundTripAndAcceptSparseCorrections() throws Exception
    {
        UUID patient = patient(first);
        UUID legacy = UUID.randomUUID();
        fixtureVisit(first, patient, legacy, VISIT_INSTANT.minusSeconds(60), VISIT_INSTANT, "Legacy note.");
        Browser browser = login(owner);
        JsonNode created = response(browser.post(path(patient), """
            {"consultationDate":"%s", "note":"Kept note.", "motif":"  Review  ", "symptoms":"Fictional symptoms",
              "medicalObservations":"Line one\u005c\u005cnLine two", "clinicalExamination":"Fictional exam",
              "bloodPressure":"12.5/8", "heartRate":72, "temperatureC":0, "weightKg":62.35,
              "diagnosis":"Fictional hypothesis", "treatment":"Fictional plan", "recommendations":"Rest",
              "followUp":"Review as needed"}
            """.formatted(VISIT), true), 201);
        assertEquals("Review", created.get("motif").asString());
        assertEquals("Fictional symptoms", created.get("symptoms").asString());
        assertEquals("Line one\nLine two", created.get("medicalObservations").asString());
        assertEquals("Fictional exam", created.get("clinicalExamination").asString());
        assertEquals("12.5/8", created.get("bloodPressure").asString());
        assertEquals(72, created.get("heartRate").asInt());
        assertEquals(0.0, created.get("temperatureC").asDouble());
        assertEquals(62.35, created.get("weightKg").asDouble());
        assertEquals("Fictional hypothesis", created.get("diagnosis").asString());
        assertEquals("Fictional plan", created.get("treatment").asString());
        assertEquals("Rest", created.get("recommendations").asString());
        assertEquals("Review as needed", created.get("followUp").asString());

        JsonNode page = response(browser.get(path(patient)), 200);
        assertEquals(2, page.get("totalElements").asInt());
        assertEquals(created, page.get("content").get(0));
        JsonNode oldRow = page.get("content").get(1);
        assertEquals("Legacy note.", oldRow.get("note").asString());
        assertEmptyClinicalFields(oldRow);

        UUID id = UUID.fromString(created.get("id").asString());
        JsonNode corrected = response(browser.patch(path(patient, id), """
            {"diagnosis":"Revised hypothesis", "bloodPressure":null, "weightKg":62.3500}
            """, true), 200);
        assertEquals("Revised hypothesis", corrected.get("diagnosis").asString());
        assertTrue(corrected.get("bloodPressure").isNull());
        for (String field : List.of("id", "patientId", "consultationDate", "createdAt", "note", "motif",
            "symptoms", "medicalObservations", "clinicalExamination", "heartRate", "temperatureC", "weightKg",
            "treatment", "recommendations", "followUp"))
        {
            assertEquals(created.get(field), corrected.get(field), field);
        }
        assertTrue(timestamp(corrected, "updatedAt").isAfter(timestamp(created, "updatedAt")));
        assertEquals(corrected, response(browser.patch(path(patient, id), """
            {"diagnosis":" Revised hypothesis ", "weightKg":62.35000, "bloodPressure":"   "}
            """, true), 200));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"heartRate\":\"72\"", "\"heartRate\":72.5", "\"heartRate\":2147483648",
        "\"weightKg\":62.3500000000000000001", "\"weightKg\":0", "\"temperatureC\":1000",
        "\"symptoms\":false", "\"diagnosis\":\"\\u0000\""})
    void invalidStructuredValuesAreRejectedOnCreateAndPatch(String field) throws Exception
    {
        UUID patient = patient(first);
        UUID id = UUID.randomUUID();
        fixtureVisit(first, patient, id, VISIT_INSTANT, VISIT_INSTANT, "Legacy note.");
        Browser browser = login(owner);
        JsonNode before = response(browser.get(path(patient)), 200);
        response(browser.post(path(patient), "{\"consultationDate\":\"" + VISIT + "\"," + field + "}", true), 400);
        response(browser.patch(path(patient, id), "{" + field + "}", true), 400);
        assertEquals(before, response(browser.get(path(patient)), 200));
    }

    private static void assertEmptyClinicalFields(JsonNode body)
    {
        assertEquals(18, body.size());
        for (String field : List.of("motif", "symptoms", "medicalObservations", "clinicalExamination",
            "bloodPressure", "heartRate", "temperatureC", "weightKg", "diagnosis", "treatment", "recommendations",
            "followUp"))
        {
            assertTrue(body.has(field) && body.get(field).isNull(), field);
        }
    }

    @Test
    void patchingOnlyTheDatePreservesTheNote() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        String note = "Fictional retained note.";
        fixtureVisit(first, patient, visit, VISIT_INSTANT.minusSeconds(60), VISIT_INSTANT, note);

        JsonNode body = response(login(owner).patch(path(patient, visit), DATE_ONLY, true), 200);

        assertEquals(VISIT_INSTANT, timestamp(body, "consultationDate"));
        assertEquals(note, body.get("note").asString());
        assertEquals(note, consultationState(first, visit).get("note"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"note\":null}", "{\"note\":\"   \"}"})
    void clearingTheNotePreservesAnOmittedDate(String input) throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, "Fictional note to clear.");

        JsonNode body = response(login(owner).patch(path(patient, visit), input, true), 200);

        assertTrue(body.get("note").isNull());
        assertEquals(VISIT_INSTANT, timestamp(body, "consultationDate"));
        Map<String, Object> stored = consultationState(first, visit);
        assertNull(stored.get("note"));
        assertEquals(VISIT_INSTANT, ((Timestamp) stored.get("consultation_date")).toInstant());
    }

    @Test
    void emptyAndNormalizedEquivalentPatchesDoNotWriteOrAudit() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        String note = "Fictional normalized note.";
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT.plusSeconds(60), note);
        Browser browser = login(owner);
        JsonNode original = response(browser.get(path(patient)), 200).get("content").get(0);
        Map<String, Object> before = consultationState(first, visit);
        String equivalent = JSON.writeValueAsString(Map.of("consultationDate", VISIT, "note", "  " + note + "  "));

        for (String input : List.of("{}", equivalent))
        {
            assertEquals(original, response(browser.patch(path(patient, visit), input, true), 200));
            assertEquals(before, consultationState(first, visit));
            assertEquals(0L, auditCount(first, visit));
        }
    }

    @Test
    void rejectsMissingAndMalformedPatchDocuments() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        Browser browser = login(owner);
        Map<String, Object> before = consultationState(first, visit);
        for (String document : List.of("", "null", "[]", "\"Fictional root\"", "{\"note\":"))
        {
            assertError(browser.patch(path(patient, visit), document, true), 400, "INVALID_INPUT");
        }
        assertEquals(before, consultationState(first, visit));
        assertEquals(0L, auditCount(first, visit));
    }

    @Test
    void rejectsUnknownAndImmutablePatchFieldsEvenWhenANoteIsValid() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        Browser browser = login(owner);
        Map<String, Object> before = consultationState(first, visit);
        for (String field : List.of("unknownField", "id", "patientId", "createdAt", "updatedAt", "cabinetId", "schema"))
        {
            String document = JSON.writeValueAsString(Map.of(field, "Fictional unknown", "note", "Fictional note."));
            assertError(browser.patch(path(patient, visit), document, true), 400, "INVALID_INPUT");
        }
        assertEquals(before, consultationState(first, visit));
        assertEquals(0L, auditCount(first, visit));
    }

    @Test
    void rejectsNullInvalidAndFuturePatchDates() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        Browser browser = login(owner);
        Map<String, Object> before = consultationState(first, visit);
        for (String date : List.of("null", "123", "\"\"", "\"2024-02-30T10:00:00Z\"", "\"2024-06-15T12:30:00\"",
            "\"0000-06-15T12:30:00Z\"", "\"9999-06-15T12:30:00Z\""))
        {
            String document = "{\"consultationDate\":" + date + ",\"note\":\"Fictional note.\"}";
            JsonNode error = assertError(browser.patch(path(patient, visit), document, true), 400, "INVALID_INPUT");
            assertTrue(error.path("fieldErrors").has("consultationDate"));
        }
        assertEquals(before, consultationState(first, visit));
        assertEquals(0L, auditCount(first, visit));
    }

    @Test
    void rejectsInvalidPatchNotes() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        Browser browser = login(owner);
        Map<String, Object> before = consultationState(first, visit);
        for (String note : List.of("123", "true", "[]", "{}", "\"" + "x".repeat(10_001) + "\"",
            "\"Fictional \\u0000\"", "\"Fictional \\uD800\"", "\"Fictional \\uDC00\""))
        {
            String document = "{\"consultationDate\":\"2024-06-10T12:30:00Z\",\"note\":" + note + "}";
            JsonNode error = assertError(browser.patch(path(patient, visit), document, true), 400, "INVALID_INPUT");
            assertTrue(error.path("fieldErrors").has("note"));
        }
        assertEquals(before, consultationState(first, visit));
        assertEquals(0L, auditCount(first, visit));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"note\":null}", "{\"note\":\"   \"}"})
    void missingNullAndBlankNotesRemainNull(String optional) throws Exception
    {
        UUID patient = patient(first);
        String input = "{\"consultationDate\":\"" + VISIT + "\""
            + (optional.equals("{}") ? "}" : "," + optional.substring(1));
        JsonNode saved = response(login(owner).post(path(patient), input, true), 201);
        assertTrue(saved.get("note").isNull());
        assertNull(jdbc.queryForObject("SELECT note FROM " + table(first, "consultations") + " WHERE id = ?",
            String.class, UUID.fromString(saved.get("id").asString())));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}", "{\"consultationDate\":null}", "{\"consultationDate\":\"\"}", "{\"consultationDate\":123}",
        "{\"consultationDate\":\"2024-02-30T10:00:00Z\"}", "{\"consultationDate\":\"2024-06-15T12:30:00\"}",
        "{\"consultationDate\":\"0000-06-15T12:30:00Z\"}", "{\"consultationDate\":\"9999-06-15T12:30:00Z\"}"
    })
    void rejectsMissingOrInvalidConsultationDateWithoutPersisting(String input) throws Exception
    {
        UUID patient = patient(first);
        assertError(login(owner).post(path(patient), input, true), 400, "INVALID_INPUT");
        assertEquals(0L, consultationCount(first, patient));
    }

    @Test
    void rejectsBodyPatientIdentifierAndInvalidNotes() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        for (Map<String, Object> input : List.<Map<String, Object>>of(
            Map.of("patientId", UUID.randomUUID(), "consultationDate", VISIT),
            Map.of("note", 123, "consultationDate", VISIT),
            Map.of("note", "x".repeat(10_001), "consultationDate", VISIT),
            Map.of("note", "Fictional\0invalid", "consultationDate", VISIT)))
        {
            assertError(browser.post(path(patient), JSON.writeValueAsString(input), true), 400, "INVALID_INPUT");
        }
        assertEquals(0L, consultationCount(first, patient));
    }

    @Test
    void rejectsUnpairedSurrogatesInsteadOfSilentlyChangingTheNote() throws Exception
    {
        UUID patient = patient(first);
        Browser browser = login(owner);
        for (String codeUnit : List.of("D800", "DC00"))
        {
            String input = "{\"consultationDate\":\"" + VISIT + "\",\"note\":\"Fictional \\u" + codeUnit + "\"}";
            assertError(browser.post(path(patient), input, true), 400, "INVALID_INPUT");
        }
        assertEquals(0L, consultationCount(first, patient));
    }

    @Test
    void emptyHistoryReturnsDefaultPaginationAndOneValueFreeViewAudit() throws Exception
    {
        UUID patient = patient(first);
        JsonNode page = response(login(owner).get(path(patient)), 200);
        assertPage(page, 0, 20, 0, 0, List.of());
        assertAudit(first, "medical_record", patient, "VIEW", owner);
    }

    @Test
    void historyUsesConsultationDateAndDescendingUuidAcrossPagesWithExactPatientTotals() throws Exception
    {
        UUID patient = patient(first);
        UUID oldest = UUID.randomUUID();
        UUID lower = new UUID(0, 1);
        UUID higher = new UUID(Long.MIN_VALUE, 1);
        Instant older = VISIT_INSTANT.minusSeconds(3600);
        fixtureVisit(first, patient, oldest, older, VISIT_INSTANT.plusSeconds(5), "Fictional older visit.");
        fixtureVisit(first, patient, higher, VISIT_INSTANT, VISIT_INSTANT, null);
        fixtureVisit(first, patient, lower, VISIT_INSTANT, VISIT_INSTANT.plusSeconds(10), "Fictional tied visit.");
        fixtureVisit(first, patient(first), UUID.randomUUID(), VISIT_INSTANT.plusSeconds(60), VISIT_INSTANT, null);
        Browser browser = login(owner);
        JsonNode firstPage = response(browser.get(path(patient) + "?size=2"), 200);
        assertPage(firstPage, 0, 2, 3, 2, List.of(higher, lower));
        assertTrue(firstPage.get("content").get(0).get("note").isNull());
        assertEquals(VISIT_INSTANT, timestamp(firstPage.get("content").get(0), "consultationDate"));
        JsonNode nextPage = response(browser.get(path(patient) + "?page=1&size=2"), 200);
        assertPage(nextPage, 1, 2, 3, 2, List.of(oldest));
        assertPage(response(browser.get(path(patient) + "?page=2&size=2"), 200), 2, 2, 3, 2, List.of());
        assertPage(response(browser.get(path(patient) + "?size=100"), 200), 0, 100, 3, 1,
            List.of(higher, lower, oldest));
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=-1", "size=0", "size=101", "page=no", "size=1.5", "page=2147483647&size=2"})
    void rejectsInvalidPagination(String query) throws Exception
    {
        assertError(login(owner).get(path(patient(first)) + "?" + query), 400, "INVALID_INPUT");
    }

    @Test
    void unknownForeignAndWrongCabinetPatientsHaveTheSame404ForBothMethods() throws Exception
    {
        Browser browser = login(owner);
        UUID foreign = patient(second);
        UUID misfiled = UUID.randomUUID();
        fixturePatient(first, second.cabinetId(), misfiled);
        for (UUID patient : List.of(UUID.randomUUID(), foreign, misfiled))
        {
            assertError(browser.get(path(patient)), 404, "PATIENT_NOT_FOUND");
            assertError(browser.post(path(patient), DATE_ONLY, true), 404, "PATIENT_NOT_FOUND");
        }
        assertEquals(0L, consultationCount(first, misfiled));
        assertEquals(0L, consultationCount(second, foreign));
    }

    @Test
    void samePatientUuidInIndependentCabinetsDoesNotCrossReadWriteOrAuditBoundaries() throws Exception
    {
        UUID patient = patient(first);
        fixturePatient(second, second.cabinetId(), patient);
        Browser other = login(otherOwner);
        Browser own = login(owner);
        JsonNode foreign = response(other.post(path(patient), DATE_ONLY, true), 201);
        String spoofedPath = path(patient) + "?cabinetId=" + second.cabinetId() + "&schema=" + second.schemaName();
        assertPage(response(own.get(spoofedPath), 200), 0, 20, 0, 0, List.of());
        JsonNode local = response(own.post(spoofedPath, DATE_ONLY, true), 201);
        assertEquals(local, response(own.get(path(patient)), 200).get("content").get(0));
        assertEquals(foreign, response(other.get(path(patient)), 200).get("content").get(0));
        assertEquals(1L, consultationCount(first, patient));
        assertEquals(1L, consultationCount(second, patient));
        UUID localId = UUID.fromString(local.get("id").asString());
        UUID foreignId = UUID.fromString(foreign.get("id").asString());
        assertAudit(first, "consultation", localId, "CREATE", owner);
        assertAudit(second, "consultation", foreignId, "CREATE", otherOwner);
        assertEquals(0L, auditCount(first, foreignId, otherOwner));
        assertEquals(0L, auditCount(second, localId, owner));
        assertEquals(2L, auditCount(first, patient, owner));
        assertEquals(1L, auditCount(second, patient, otherOwner));
        assertEquals(0L, auditCount(first, patient, otherOwner));
        assertEquals(0L, auditCount(second, patient, owner));
    }

    @Test
    void requiresAuthenticationReadPermissionAndCsrfProtectedWritePermission() throws Exception
    {
        UUID patient = patient(first);
        String path = path(patient);
        assertError(new Browser(port).get(path), 401, "AUTHENTICATION_FAILED");
        Browser noGrant = login(ungranted);
        assertError(noGrant.get(path), 403, "ACCESS_DENIED");
        assertError(noGrant.post(path, DATE_ONLY, true), 403, "ACCESS_DENIED");
        Browser readOnly = login(reader);
        assertPage(response(readOnly.get(path), 200), 0, 20, 0, 0, List.of());
        assertError(readOnly.post(path, DATE_ONLY, true), 403, "ACCESS_DENIED");
        assertEquals(403, login(owner).post(path, DATE_ONLY, false).statusCode());
        assertEquals(0L, consultationCount(first, patient));
    }

    @Test
    void auditFailureRollsBackTheConsultation() throws Exception
    {
        UUID patient = patient(first);
        String auditTable = table(first, "audit_logs");
        jdbc.execute("ALTER TABLE " + auditTable + " ADD CONSTRAINT test_deny_consultation_create"
            + " CHECK (entity_type <> 'consultation' OR operation <> 'CREATE') NOT VALID");
        try
        {
            assertError(login(owner).post(path(patient), DATE_ONLY, true), 500, "UNAVAILABLE");
            assertEquals(0L, consultationCount(first, patient));
        } finally
        {
            jdbc.execute("ALTER TABLE " + auditTable + " DROP CONSTRAINT test_deny_consultation_create");
        }
    }

    @Test
    void prescriptionContextReturnsOnlySavedDesignAndNameAndAuditsThePatientView() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, "Fictional private consultation note.");
        Map<String, Object> before = consultationState(first, visit);
        Browser browser = login(owner);
        String endpoint = path(patient, visit) + "/prescription-context";
        assertEquals(JSON.readTree("{\"savedDesign\":null,\"doctorFullName\":null}"),
            response(browser.get(endpoint), 200));
        assertAudit(first, "medical_record", patient, "VIEW", owner);
        assertEquals(0L, auditCount(first, visit));

        String layout = """
            {"elements":[],"dateSlot":{"y":46,"style":{"font":"sans","size":12,"align":"center","spacing":1}},
             "bodyStyle":{"font":"sans","size":12,"align":"left","spacing":1}}
            """;
        var designContext = browser.get("/api/prescriptions/design");
        String token = designContext.headers().firstValue("X-Prescription-Context").orElseThrow();
        HttpRequest.Builder request = browser.request("/api/prescriptions/design")
            .header("X-Prescription-Context", token)
            .header("Content-Type", "application/json").header("X-XSRF-TOKEN", browser.csrf())
            .PUT(HttpRequest.BodyPublishers.ofString(layout));
        JsonNode design = response(browser.send(request), 200);
        assertEquals(JSON.readTree(layout), design.get("savedDesign"));
        assertEquals(design, response(browser.get(endpoint), 200));
        assertEquals(2L, auditCount(first, patient, owner));
        assertEquals(0L, auditCount(first, visit));
        assertEquals(before, consultationState(first, visit));
    }

    @Test
    void prescriptionContextRejectsWrongPatientUnknownConsultationAndCrossTenantIdsWithoutAuditing() throws Exception
    {
        UUID patient = patient(first);
        UUID sibling = patient(first);
        UUID foreignPatient = patient(second);
        UUID visit = UUID.randomUUID();
        UUID foreignVisit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        fixtureVisit(second, foreignPatient, foreignVisit, VISIT_INSTANT, VISIT_INSTANT, null);
        Browser browser = login(owner);
        assertError(browser.get(path(sibling, visit) + "/prescription-context"), 404, "CONSULTATION_NOT_FOUND");
        assertError(browser.get(path(patient, UUID.randomUUID()) + "/prescription-context"),
            404, "CONSULTATION_NOT_FOUND");
        assertError(browser.get(path(patient, foreignVisit) + "/prescription-context"), 404, "CONSULTATION_NOT_FOUND");
        assertError(browser.get(path(foreignPatient, foreignVisit) + "/prescription-context"),
            404, "PATIENT_NOT_FOUND");
        assertError(browser.get(path(UUID.randomUUID(), visit) + "/prescription-context"), 404, "PATIENT_NOT_FOUND");
        assertEquals(0L, auditCount(first, patient));
        assertEquals(0L, auditCount(first, sibling));
        assertEquals(0L, auditCount(second, foreignPatient));
    }

    @Test
    void prescriptionContextRequiresOwnershipEvenWhenOrdinaryConsultationAccessIsAllowed() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        String endpoint = path(patient, visit) + "/prescription-context";
        assertError(new Browser(port).get(endpoint), 401, "AUTHENTICATION_FAILED");
        assertError(login(reader).get(endpoint), 403, "ACCESS_DENIED");
        Browser writable = login(writer);
        assertError(writable.get(endpoint), 403, "ACCESS_DENIED");
        assertEquals(0L, auditCount(first, patient));
        response(writable.get(path(patient)), 200);
        response(writable.patch(path(patient, visit), "{\"note\":\"Changed\"}", true), 200);
    }

    @Test
    void prescriptionContextIsNotReturnedWhenItsMandatoryAuditFails() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        String auditTable = table(first, "audit_logs");
        jdbc.execute("ALTER TABLE " + auditTable + " ADD CONSTRAINT test_deny_consultation_context_view"
            + " CHECK (entity_type <> 'medical_record' OR operation <> 'VIEW') NOT VALID");
        try
        {
            assertError(login(owner).get(path(patient, visit) + "/prescription-context"), 500, "UNAVAILABLE");
            assertEquals(0L, auditCount(first, patient));
        } finally
        {
            jdbc.execute("ALTER TABLE " + auditTable + " DROP CONSTRAINT test_deny_consultation_context_view");
        }
    }

    @Test
    void patchShowsNoConsultationForUnknownOrMismatchedPatientConsultationPairs() throws Exception
    {
        UUID patient = patient(first);
        UUID sibling = patient(first);
        UUID visit = UUID.randomUUID();
        UUID wrongCabinet = UUID.randomUUID();
        fixturePatient(first, second.cabinetId(), wrongCabinet);
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        Browser browser = login(owner);
        Map<String, Object> before = consultationState(first, visit);
        String change = "{\"note\":\"Fictional wrong patient change.\"}";

        assertError(browser.patch(path(UUID.randomUUID(), visit), change, true), 404, "PATIENT_NOT_FOUND");
        assertError(browser.patch(path(wrongCabinet, visit), change, true), 404, "PATIENT_NOT_FOUND");
        assertError(browser.patch(path(patient(second), visit), change, true), 404, "PATIENT_NOT_FOUND");
        assertError(browser.patch(path(patient, UUID.randomUUID()), change, true), 404, "CONSULTATION_NOT_FOUND");
        assertError(browser.patch(path(sibling, visit), change, true), 404, "CONSULTATION_NOT_FOUND");
        assertEquals(before, consultationState(first, visit));
        assertEquals(0L, auditCount(first, visit));
    }

    @Test
    void patchUsesTheAuthorizedTenantEvenWithIdenticalPatientAndConsultationIds() throws Exception
    {
        UUID patient = patient(first);
        fixturePatient(second, second.cabinetId(), patient);
        UUID foreignOnly = UUID.randomUUID();
        UUID shared = UUID.randomUUID();
        fixtureVisit(first, patient, shared, VISIT_INSTANT, VISIT_INSTANT, "Fictional local note.");
        fixtureVisit(second, patient, shared, VISIT_INSTANT, VISIT_INSTANT, "Fictional foreign note.");
        fixtureVisit(second, patient, foreignOnly, VISIT_INSTANT, VISIT_INSTANT, null);
        Map<String, Object> foreignOnlyBefore = consultationState(second, foreignOnly);
        Map<String, Object> foreignBefore = consultationState(second, shared);
        String query = "?cabinetId=" + second.cabinetId() + "&schema=" + second.schemaName();
        String change = "{\"note\":\"Fictional local change.\",\"diagnosis\":\"Fictional local hypothesis.\"}";
        Browser browser = login(owner);

        assertError(browser.patch(path(patient, foreignOnly) + query, change, true), 404, "CONSULTATION_NOT_FOUND");
        JsonNode body = response(browser.patch(path(patient, shared) + query, change, true), 200);

        assertEquals("Fictional local change.", body.get("note").asString());
        assertEquals("Fictional local change.", consultationState(first, shared).get("note"));
        assertEquals("Fictional local hypothesis.", body.get("diagnosis").asString());
        assertNull(jdbc.queryForObject("SELECT diagnosis FROM " + table(second, "consultations") + " WHERE id = ?",
            String.class, shared));
        assertEquals(foreignBefore, consultationState(second, shared));
        assertEquals(foreignOnlyBefore, consultationState(second, foreignOnly));
        assertEquals(0L, auditCount(first, foreignOnly));
        assertEquals(0L, auditCount(second, foreignOnly));
        assertEquals(0L, auditCount(second, shared));
        assertAudit(first, "consultation", shared, "UPDATE", owner);
    }

    @Test
    void patchRequiresAuthenticatedWritePermissionAndValidCsrf() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        Map<String, Object> before = consultationState(first, visit);
        String endpoint = path(patient, visit);
        String change = "{\"note\":\"Fictional unauthorized change.\"}";
        Browser anonymous = new Browser(port);
        assertEquals(204, anonymous.get("/api/auth/csrf").statusCode());

        assertError(anonymous.patch(endpoint, change, true), 401, "AUTHENTICATION_FAILED");
        assertError(login(ungranted).patch(endpoint, change, true), 403, "ACCESS_DENIED");
        assertError(login(reader).patch(endpoint, change, true), 403, "ACCESS_DENIED");
        Browser writable = login(writer);
        assertError(writable.patch(endpoint, change, false), 403, "ACCESS_DENIED");
        assertError(writable.patchWithToken(endpoint, change, "fictional-invalid-token"), 403, "ACCESS_DENIED");
        assertEquals(before, consultationState(first, visit));
        assertEquals(0L, auditCount(first, visit));
    }

    @Test
    void patchAllowsASecretaryWithExplicitReadWritePermission() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        String change = "{\"note\":\"Fictional authorized change.\"}";

        JsonNode body = response(login(writer).patch(path(patient, visit), change, true), 200);

        assertEquals("Fictional authorized change.", body.get("note").asString());
        assertAudit(first, "consultation", visit, "UPDATE", writer);
    }

    @Test
    void updateAuditFailureRollsBackTheConsultationPatch() throws Exception
    {
        UUID patient = patient(first);
        UUID visit = UUID.randomUUID();
        fixtureVisit(first, patient, visit, VISIT_INSTANT, VISIT_INSTANT, null);
        Map<String, Object> before = consultationState(first, visit);
        Browser browser = login(owner);
        String auditTable = table(first, "audit_logs");
        String change = "{\"consultationDate\":\"2024-06-10T12:30:00Z\",\"note\":\"Fictional audit rollback note.\"}";
        jdbc.execute("ALTER TABLE " + auditTable + " ADD CONSTRAINT test_deny_consultation_update"
            + " CHECK (entity_type <> 'consultation' OR operation <> 'UPDATE') NOT VALID");
        try
        {
            assertError(browser.patch(path(patient, visit), change, true), 500, "UNAVAILABLE");
            assertEquals(before, consultationState(first, visit));
            assertEquals(0L, auditCount(first, visit));
        } finally
        {
            jdbc.execute("ALTER TABLE " + auditTable + " DROP CONSTRAINT test_deny_consultation_update");
        }
        response(browser.patch(path(patient, visit), change, true), 200);
        assertAudit(first, "consultation", visit, "UPDATE", owner);
    }

    private UUID patient(TestFixtures.CabinetFixture tenant)
    {
        UUID id = UUID.randomUUID();
        fixturePatient(tenant, tenant.cabinetId(), id);
        return id;
    }

    private void fixturePatient(TestFixtures.CabinetFixture tenant, UUID cabinet, UUID id)
    {
        jdbc.update("INSERT INTO " + table(tenant, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, initial_note,"
            + " created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional', 'Patient', 'Separate initial note.', now(), now())",
            id, cabinet, id.toString());
    }

    private void fixtureVisit(TestFixtures.CabinetFixture tenant, UUID patient, UUID visit, Instant date,
                              Instant created, String note)
    {
        jdbc.update("INSERT INTO " + table(tenant, "consultations")
            + " (id, patient_id, consultation_date, note, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            visit, patient, Timestamp.from(date), note, Timestamp.from(created), Timestamp.from(created));
    }

    private Map<String, Object> consultationState(TestFixtures.CabinetFixture tenant, UUID visit)
    {
        return jdbc.queryForMap("SELECT patient_id, consultation_date, note, created_at, updated_at FROM "
            + table(tenant, "consultations") + " WHERE id = ?", visit);
    }

    private long consultationCount(TestFixtures.CabinetFixture tenant, UUID patient)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(tenant, "consultations") + " WHERE patient_id = ?",
            Long.class, patient);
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

    private void assertAudit(TestFixtures.CabinetFixture tenant, String type, UUID entityId, String operation,
                             UUID actor)
    {
        Map<String, Object> event = jdbc.queryForMap("SELECT cabinet_id, user_id, previous_values, new_values,"
            + " changed_fields, metadata FROM " + table(tenant, "audit_logs")
            + " WHERE entity_type = ? AND entity_id = ? AND operation = ?", type, entityId, operation);
        assertEquals(tenant.cabinetId(), event.get("cabinet_id"));
        assertEquals(actor, event.get("user_id"));
        for (String field : List.of("previous_values", "new_values", "changed_fields", "metadata"))
        {
            assertNull(event.get(field));
        }
    }

    private long auditCount(TestFixtures.CabinetFixture tenant, UUID entityId)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(tenant, "audit_logs") + " WHERE entity_id = ?",
            Long.class, entityId);
    }

    private long auditCount(TestFixtures.CabinetFixture tenant, UUID entityId, UUID actor)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(tenant, "audit_logs")
            + " WHERE entity_id = ? AND user_id = ?", Long.class, entityId, actor);
    }

    private static Instant timestamp(JsonNode item, String field)
    {
        return Instant.parse(item.get(field).asString());
    }

    private static JsonNode response(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    private static JsonNode assertError(HttpResponse<String> response, int status, String code)
    {
        JsonNode error = response(response, status);
        assertEquals(code, error.get("code").asString());
        assertFalse(response.body().contains("test_deny_consultation_"));
        assertFalse(response.body().contains("Fictional"));
        return error;
    }

    private static void assertPage(JsonNode body, int page, int size, long total, int pages, List<UUID> ids)
    {
        assertEquals(5, body.size());
        assertEquals(page, body.get("page").asInt());
        assertEquals(size, body.get("size").asInt());
        assertEquals(total, body.get("totalElements").asLong());
        assertEquals(pages, body.get("totalPages").asInt());
        JsonNode content = body.get("content");
        assertTrue(content.isArray());
        assertEquals(ids.size(), content.size());
        for (int i = 0; i < ids.size(); i++)
        {
            assertEquals(ids.get(i).toString(), content.get(i).get("id").asString());
        }
    }

    private static String path(UUID patient)
    {
        return "/api/patients/" + patient + "/consultations";
    }

    private static String path(UUID patient, UUID consultation)
    {
        return path(patient) + "/" + consultation;
    }

    private static String table(TestFixtures.CabinetFixture tenant, String name)
    {
        return OwnedTestDatabase.identifier(tenant.schemaName()) + "." + OwnedTestDatabase.identifier(name);
    }

    private static String platformTable(String name)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + OwnedTestDatabase.identifier(name);
    }

    /** Cookie-backed client exercising the real session and CSRF filters. */
    private static final class Browser
    {
        /** Application's random server port. */
        private final int port;
        /** Cookie store for the authenticated session and CSRF token. */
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

        HttpResponse<String> post(String path, String body, boolean useCsrf) throws Exception
        {
            var request = request(path).header("Content-Type", "application/json");
            if (useCsrf)
            {
                request.header("X-XSRF-TOKEN", csrf());
            }
            return send(request.POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        HttpResponse<String> patch(String path, String body, boolean useCsrf) throws Exception
        {
            return patchWithToken(path, body, useCsrf ? csrf() : null);
        }

        HttpResponse<String> patchWithToken(String path, String body, String token) throws Exception
        {
            var request = request(path).header("Content-Type", "application/json");
            if (token != null)
            {
                request.header("X-XSRF-TOKEN", token);
            }
            return send(request.method("PATCH", HttpRequest.BodyPublishers.ofString(body)));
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
                .map(java.net.HttpCookie::getValue).findFirst().orElseThrow();
        }
    }
}

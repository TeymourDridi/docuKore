package com.docukore.cabinet.appointment;

import com.docukore.support.HttpErrorContract;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.support.DiagnosticRouteAssertions;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestConstructor;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real HTTP appointment contracts through sessions, tenant routing and the restricted runtime role. */
@ActiveProfiles("test")
@org.springframework.test.context.TestPropertySource(properties = "docukore.diagnostics.directory=target/wp2-http")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppointmentHttpIntegrationTest extends SharedSpringBootTest
{
    /** Class-owned platform and tenant namespace receipts. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("appointment_http");
    /** JSON codec used for fictional request and response assertions. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Cabinet zone chosen explicitly by the fictional owner. */
    private static final String NEW_YORK = "America/New_York";
    /** First cabinet fixture and its real HTTP/session composition. */
    private final AppointmentHttpFixture fixture;
    /** Fixture JDBC role used only for synthetic rows and state assertions. */
    private final JdbcTemplate jdbc;

    AppointmentHttpIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
                                   PasswordEncoder passwords)
    {
        fixture = new AppointmentHttpFixture(PLATFORM, dataSource, passwords, port);
        jdbc = fixture.jdbc();
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @AfterAll
    void removeOnlyOwnedFixtures()
    {
        fixture.close();
        PLATFORM.close();
    }

    @Test
    @Order(1)
    void contextStartsUnsetAndRequiresAnExplicitOwnerChoice() throws Exception
    {
        JsonNode context = json(fixture.login(fixture.owner()).get("/api/appointments/context"), 200);

        assertTrue(context.get("timeZone").isNull());
        assertTrue(context.get("today").isNull());
        assertTrue(context.get("canWrite").asBoolean());
        assertTrue(context.get("canInitializeTimeZone").asBoolean());
    }

    @Test
    @Order(2)
    void ownerInitializesZoneAndARepeatIsAValueFreeNoOp() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        JsonNode selected = json(browser.put("/api/appointments/time-zone", JSON.writeValueAsString(
            Map.of("timeZone", NEW_YORK))), 200);
        assertEquals(NEW_YORK, selected.get("timeZone").asString());
        assertFalse(selected.get("today").isNull());

        long updatesBefore = auditCount("cabinet", fixture.firstCabinet().cabinetId(), "UPDATE");
        JsonNode repeated = json(browser.put("/api/appointments/time-zone", JSON.writeValueAsString(
            Map.of("timeZone", NEW_YORK))), 200);
        assertEquals(selected, repeated);
        assertEquals(updatesBefore, auditCount("cabinet", fixture.firstCabinet().cabinetId(), "UPDATE"));
    }

    @Test
    @Order(3)
    void permissionsAreFreshAndReadDoesNotGrantMutation() throws Exception
    {
        AppointmentHttpFixture.Browser owner = fixture.login(fixture.owner());
        AppointmentHttpFixture.Browser coOwner = fixture.login(fixture.coOwner());
        AppointmentHttpFixture.Browser reader = fixture.login(fixture.reader());
        AppointmentHttpFixture.Browser writer = fixture.login(fixture.readWriteMember());
        AppointmentHttpFixture.Browser ungranted = fixture.login(fixture.ungrantedSecretary());
        AppointmentHttpFixture.Browser platformAdmin = fixture.login(fixture.platformAdmin());

        assertTrue(json(owner.get("/api/appointments/context"), 200).get("canWrite").asBoolean());
        assertTrue(json(coOwner.get("/api/appointments/context"), 200).get("canWrite").asBoolean());
        assertFalse(json(reader.get("/api/appointments/context"), 200).get("canWrite").asBoolean());
        assertTrue(json(writer.get("/api/appointments/context"), 200).get("canWrite").asBoolean());
        error(ungranted.get("/api/appointments/context"), 403, "ACCESS_DENIED");
        error(platformAdmin.get("/api/appointments/context"), 403, "ACCESS_DENIED");
        error(fixture.anonymous().get("/api/appointments/context"), 401, "AUTHENTICATION_FAILED");

        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        String input = createInput(patient, "2024-01-02T09:00", 30, null, null);
        error(reader.post("/api/appointments", input), 403, "ACCESS_DENIED");
        error(ungranted.post("/api/appointments", input), 403, "ACCESS_DENIED");
        error(owner.post("/api/appointments", input, false), 403, "ACCESS_DENIED");
    }

    @Test
    @Order(4)
    void requestsRejectUnknownImmutableFieldsTypesAndInvalidPagination() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        Map<String, Object> unknown = new LinkedHashMap<>();
        unknown.put("patientId", patient.toString());
        unknown.put("localStart", "2024-01-03T09:00");
        unknown.put("durationMinutes", 30);
        unknown.put("tenantId", fixture.firstCabinet().cabinetId().toString());
        error(browser.post("/api/appointments", JSON.writeValueAsString(unknown)), 400, "INVALID_INPUT");

        Map<String, Object> wrongType = new LinkedHashMap<>();
        wrongType.put("patientId", patient.toString());
        wrongType.put("localStart", "2024-01-03T09:00");
        wrongType.put("durationMinutes", "30");
        error(browser.post("/api/appointments", JSON.writeValueAsString(wrongType)), 400, "INVALID_INPUT");
        error(browser.get("/api/appointments?page=0&size=101"), 400, "INVALID_INPUT");
        error(browser.get("/api/appointments/1-1-1-1-1"), 400, "INVALID_INPUT");
        error(browser.get("/api/appointments/" + UUID.randomUUID()
            + "/history?page=0&size=101"), 400, "INVALID_INPUT");

        Map<String, Object> cancellationOnCreate = new LinkedHashMap<>();
        cancellationOnCreate.put("patientId", patient.toString());
        cancellationOnCreate.put("localStart", "2024-01-03T09:00");
        cancellationOnCreate.put("durationMinutes", 30);
        cancellationOnCreate.put("cancellationReason", null);
        error(browser.post("/api/appointments", JSON.writeValueAsString(cancellationOnCreate)),
            400, "INVALID_INPUT");

        Map<String, Object> immutable = new LinkedHashMap<>();
        immutable.put("version", 1);
        immutable.put("patientId", patient.toString());
        immutable.put("createdBy", fixture.owner().toString());
        error(browser.patch("/api/appointments/" + UUID.randomUUID(), JSON.writeValueAsString(immutable)),
            400, "INVALID_INPUT");

        Map<String, Object> decimalVersion = Map.of("version", 1.5, "status", "CANCELLED");
        error(browser.patch("/api/appointments/" + UUID.randomUUID() + "/status",
            JSON.writeValueAsString(decimalVersion)), 400, "INVALID_INPUT");
    }

    @Test
    @Order(5)
    void createsDetailAndCurrentPatientIdentityWithoutClinicalOrAuditPayloadCopies() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        long consultationsBefore = count(fixture.firstCabinet(), "consultations");
        String reason = "Fictional follow-up scheduling reason.";
        String notes = "Fictional scheduling note only.";
        HttpResponse<String> raw = browser.post("/api/appointments", createInput(patient,
            "2024-01-04T09:00", 30, reason, notes));
        JsonNode created = json(raw, 201);
        UUID appointment = UUID.fromString(created.get("id").asString());
        assertTrue(raw.headers().firstValue("Location").orElse("").endsWith(appointment.toString()));
        assertEquals(patient.toString(), created.get("patient").get("id").asString());
        assertEquals("Fictional", created.get("patient").get("firstName").asString());
        assertEquals("Appointment", created.get("patient").get("familyName").asString());
        assertEquals(reason, created.get("reason").asString());
        assertEquals(notes, created.get("notes").asString());
        assertEquals("SCHEDULED", created.get("status").asText());
        assertEquals(1, created.get("version").asInt());
        assertFalse(created.has("creator"));
        assertEquals(consultationsBefore, count(fixture.firstCabinet(), "consultations"));

        updatePatientIdentity(patient);
        JsonNode refreshed = json(browser.get("/api/appointments/" + appointment), 200);
        assertEquals("Updated", refreshed.get("patient").get("firstName").asString());
        assertEquals("Identity", refreshed.get("patient").get("familyName").asString());
        assertEquals("+12125550123", refreshed.get("patient").get("phone").asString());
        assertAuditValueFree(appointment, "CREATE");
        assertEquals(1, count(fixture.firstCabinet(), "appointment_events", appointment));
    }

    @Test
    @Order(6)
    void dayRowsUseHalfOpenBoundariesPaginationAndExcludeFreeText() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID early = fixture.insertPatient(fixture.firstCabinet());
        UUID middle = fixture.insertPatient(fixture.firstCabinet());
        UUID crossMidnight = fixture.insertPatient(fixture.firstCabinet());
        UUID cancelled = fixture.insertPatient(fixture.firstCabinet());
        UUID endsAtMidnight = fixture.insertPatient(fixture.firstCabinet());
        create(browser, early, "2024-02-10T09:00", 30, "hidden early", "hidden notes");
        create(browser, middle, "2024-02-10T10:00", 30, "hidden middle", "hidden notes");
        create(browser, crossMidnight, "2024-02-09T23:45", 30, "hidden crossing", "hidden notes");
        JsonNode cancelledAppointment = create(browser, cancelled, "2024-02-10T11:00", 30,
            "hidden cancelled", "hidden notes");
        status(browser, cancelledAppointment, "CANCELLED", null);
        create(browser, endsAtMidnight, "2024-02-10T23:30", 30, "hidden end", "hidden notes");

        JsonNode page = json(browser.get("/api/appointments?date=2024-02-10&page=0&size=2"), 200);
        assertEquals(5, page.get("totalElements").asInt());
        assertEquals(3, page.get("totalPages").asInt());
        assertEquals(2, page.get("content").size());
        for (JsonNode row : page.get("content"))
        {
            assertFalse(row.has("reason"));
            assertFalse(row.has("notes"));
            assertFalse(row.has("cancellationReason"));
        }
        JsonNode lastPage = json(browser.get("/api/appointments?date=2024-02-10&page=2&size=2"), 200);
        assertEquals(1, lastPage.get("content").size());
        assertEquals(0, json(browser.get("/api/appointments?date=2024-02-11&page=0&size=50"), 200)
            .get("totalElements").asInt());
    }

    @Test
    @Order(7)
    void rejectsDstGapReportsAmbiguousOffsetsAndUsesTwentyThreeHourDay() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID gapPatient = fixture.insertPatient(fixture.firstCabinet());
        error(browser.post("/api/appointments", createInput(gapPatient, "2024-03-10T02:30", 30,
            null, null)), 400, "INVALID_INPUT");

        UUID overlapPatient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode ambiguous = error(browser.post("/api/appointments", createInput(overlapPatient,
            "2024-11-03T01:30", 30, null, null)), 409, "APPOINTMENT_TIME_AMBIGUOUS");
        assertTrue(ambiguous.get("validOffsets").isArray());
        assertEquals(2, ambiguous.get("validOffsets").size());
        JsonNode resolved = json(browser.post("/api/appointments", createInputWithOffset(overlapPatient,
            "2024-11-03T01:30", "-04:00", 30)), 201);
        assertEquals("-04:00", resolved.get("utcOffset").asText());

        JsonNode day = json(browser.get("/api/appointments?date=2024-03-10&page=0&size=50"), 200);
        Instant start = Instant.parse(day.get("dayStart").asText());
        Instant end = Instant.parse(day.get("dayEnd").asText());
        assertEquals(23 * 60 * 60, end.minusSeconds(start.getEpochSecond()).getEpochSecond());
    }

    @Test
    @Order(8)
    void historyIsVersionedDescendingAndPagedWithoutFreeText() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode created = create(browser, patient, "2024-04-05T09:00", 30, "reason one", "notes one");
        JsonNode edited = json(browser.patch("/api/appointments/" + created.get("id").asText(), JSON
            .writeValueAsString(Map.of("version", 1, "reason", "reason two", "notes", "notes two"))), 200);
        JsonNode arrived = status(browser, edited, "ARRIVED", null);
        UUID appointment = UUID.fromString(created.get("id").asText());
        JsonNode first = json(browser.get("/api/appointments/" + appointment + "/history?page=0&size=2"), 200);
        JsonNode second = json(browser.get("/api/appointments/" + appointment + "/history?page=1&size=2"), 200);
        assertEquals(3, first.get("totalElements").asInt());
        assertEquals(2, first.get("totalPages").asInt());
        assertEquals(3, first.get("content").get(0).get("version").asInt());
        assertEquals(2, first.get("content").get(1).get("version").asInt());
        assertEquals(1, second.get("content").get(0).get("version").asInt());
        assertEquals("ARRIVED", arrived.get("status").asText());
        for (JsonNode event : first.get("content"))
        {
            assertFalse(event.has("reason"));
            assertFalse(event.has("notes"));
            assertFalse(event.has("cancellationReason"));
        }
    }

    @Test
    @Order(9)
    void lifecycleTransitionsRespectTimingTerminalsAndReleaseCancellation() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode appointment = create(browser, patient, "2024-05-05T09:00", 30, null, null);
        JsonNode arrived = status(browser, appointment, "ARRIVED", null);
        JsonNode inProgress = status(browser, arrived, "IN_PROGRESS", null);
        JsonNode completed = status(browser, inProgress, "COMPLETED", null);
        assertEquals(4, completed.get("version").asInt());
        error(browser.patch("/api/appointments/" + appointment.get("id").asText() + "/status",
            JSON.writeValueAsString(Map.of("version", 4, "status", "CANCELLED"))), 409,
            "APPOINTMENT_TRANSITION_INVALID");

        UUID noShowPatient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode noShow = create(browser, noShowPatient, "2024-05-05T10:00", 30, null, null);
        assertEquals("NO_SHOW", status(browser, noShow, "NO_SHOW", null).get("status").asText());

        UUID cancelledPatient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode cancelled = create(browser, cancelledPatient, "2024-05-05T11:00", 30, null, null);
        JsonNode retained = status(browser, cancelled, "CANCELLED", "Fictional cancellation reason");
        assertEquals("CANCELLED", retained.get("status").asText());
        UUID replacementPatient = fixture.insertPatient(fixture.firstCabinet());
        assertEquals(201, browser.post("/api/appointments", createInput(replacementPatient,
            "2024-05-05T11:00", 30, null, null)).statusCode());
    }

    @Test
    @Order(10)
    void currentVersionNoOpsCreateNoHistoryOrUpdateAudit() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode created = create(browser, patient, "2024-06-06T09:00", 30, "same", "same");
        UUID id = UUID.fromString(created.get("id").asText());
        long historyBefore = count(fixture.firstCabinet(), "appointment_events", id);
        long auditBefore = auditCount("appointment", id, "UPDATE");
        JsonNode patch = json(browser.patch("/api/appointments/" + id, "{\"version\":1}"), 200);
        JsonNode status = json(browser.patch("/api/appointments/" + id + "/status",
            "{\"version\":1,\"status\":\"SCHEDULED\"}"), 200);
        assertEquals(1, patch.get("version").asInt());
        assertEquals(1, status.get("version").asInt());
        assertEquals(historyBefore, count(fixture.firstCabinet(), "appointment_events", id));
        assertEquals(auditBefore, auditCount("appointment", id, "UPDATE"));
    }

    @Test
    @Order(11)
    void rescheduleRetainsIdentityAndStaleVersionsCannotOverwriteIt() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode created = create(browser, patient, "2024-07-07T09:00", 30, null, null);
        UUID id = UUID.fromString(created.get("id").asText());
        JsonNode moved = json(browser.patch("/api/appointments/" + id, JSON.writeValueAsString(Map.of(
            "version", 1, "localStart", "2024-07-07T10:00", "durationMinutes", 45))), 200);
        assertEquals(id.toString(), moved.get("id").asText());
        assertEquals(2, moved.get("version").asInt());
        assertEquals("RESCHEDULED", jdbc.queryForObject("SELECT event_kind FROM "
            + fixture.tenantTable(fixture.firstCabinet(), "appointment_events")
            + " WHERE appointment_id = ? AND version = 2", String.class, id));
        error(browser.patch("/api/appointments/" + id, JSON.writeValueAsString(Map.of(
            "version", 1, "reason", "stale fictional value"))), 409, "APPOINTMENT_STALE");
        assertEquals(2, jdbc.queryForObject("SELECT version FROM "
            + fixture.tenantTable(fixture.firstCabinet(), "appointments") + " WHERE id = ?", Long.class, id));
    }

    @Test
    @Order(12)
    void overlapFailsAdjacencySucceedsAndFailureDoesNotLeakTenantContext() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID firstPatient = fixture.insertPatient(fixture.firstCabinet());
        UUID overlapPatient = fixture.insertPatient(fixture.firstCabinet());
        UUID adjacentPatient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode first = create(browser, firstPatient, "2024-08-08T09:00", 30, "private first", null);
        HttpResponse<String> overlap = browser.post("/api/appointments", createInput(overlapPatient,
            "2024-08-08T09:15", 30, null, null));
        JsonNode conflict = error(overlap, 409, "APPOINTMENT_CONFLICT");
        assertFalse(conflict.toString().contains("private first"));
        assertFalse(conflict.toString().contains(firstPatient.toString()));
        assertEquals(201, browser.post("/api/appointments", createInput(adjacentPatient,
            "2024-08-08T09:30", 30, null, null)).statusCode());
        status(browser, first, "CANCELLED", null);
        UUID replacement = fixture.insertPatient(fixture.firstCabinet());
        assertEquals(201, browser.post("/api/appointments", createInput(replacement,
            "2024-08-08T09:00", 30, null, null)).statusCode());
    }

    @Test
    @Order(13)
    void readerCanReadDetailHistoryButRevocationAndAvailabilityDenyFreshRequests() throws Exception
    {
        AppointmentHttpFixture.Browser owner = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode created = create(owner, patient, "2024-09-09T09:00", 30, null, null);
        String id = created.get("id").asText();
        AppointmentHttpFixture.Browser reader = fixture.login(fixture.reader());
        json(reader.get("/api/appointments/" + id), 200);
        json(reader.get("/api/appointments/" + id + "/history?page=0&size=20"), 200);
        json(reader.get("/api/appointments?date=2024-09-09&page=0&size=20"), 200);

        String memberships = fixture.platformTable("cabinet_memberships");
        String permissions = fixture.platformTable("membership_permissions");
        UUID membership = fixture.membershipId(fixture.reader());
        jdbc.update("UPDATE " + permissions + " SET revoked_at = now() WHERE membership_id = ?"
            + " AND permission_code = 'READ' AND revoked_at IS NULL", membership);
        try
        {
            error(reader.get("/api/appointments/" + id), 403, "ACCESS_DENIED");
        } finally
        {
            jdbc.update("UPDATE " + permissions + " SET revoked_at = NULL WHERE membership_id = ?"
                + " AND permission_code = 'READ'", membership);
        }

        jdbc.update("UPDATE " + memberships + " SET status = 'INACTIVE' WHERE id = ?", membership);
        try
        {
            error(reader.get("/api/appointments/" + id), 403, "ACCESS_DENIED");
        } finally
        {
            jdbc.update("UPDATE " + memberships + " SET status = 'ACTIVE' WHERE id = ?", membership);
        }

        String cabinets = fixture.platformTable("cabinets");
        jdbc.update("UPDATE " + cabinets + " SET administrative_status = 'SUSPENDED' WHERE id = ?",
            fixture.firstCabinet().cabinetId());
        try
        {
            error(owner.get("/api/appointments/" + id), 403, "ACCESS_DENIED");
        } finally
        {
            jdbc.update("UPDATE " + cabinets + " SET administrative_status = 'AVAILABLE' WHERE id = ?",
                fixture.firstCabinet().cabinetId());
        }
    }

    @Test
    @Order(14)
    void sameUuidAndForgedTenantFieldsCannotCrossCabinets() throws Exception
    {
        UUID samePatient = UUID.randomUUID();
        fixture.insertPatient(fixture.firstCabinet(), samePatient);
        fixture.insertPatient(fixture.secondCabinet(), samePatient);
        jdbc.update("UPDATE " + fixture.tenantTable(fixture.secondCabinet(), "patients")
            + " SET legal_given_name = 'Second', legal_family_name = 'Tenant' WHERE id = ?", samePatient);
        AppointmentHttpFixture.Browser owner = fixture.login(fixture.owner());
        AppointmentHttpFixture.Browser secondOwner = fixture.login(fixture.secondOwner());
        json(secondOwner.put("/api/appointments/time-zone", JSON.writeValueAsString(
            Map.of("timeZone", "UTC"))), 200);
        JsonNode first = create(owner, samePatient, "2024-10-10T09:00", 30, null, null);
        UUID appointmentId = UUID.fromString(first.get("id").asText());
        String firstAppointments = fixture.tenantTable(fixture.firstCabinet(), "appointments");
        String secondAppointments = fixture.tenantTable(fixture.secondCabinet(), "appointments");
        jdbc.update("INSERT INTO " + secondAppointments + " SELECT * FROM " + firstAppointments
            + " WHERE id = ?", appointmentId);
        jdbc.update("UPDATE " + secondAppointments + " SET created_by = ?, updated_by = ? WHERE id = ?",
            fixture.secondOwner(), fixture.secondOwner(), appointmentId);
        String firstEvents = fixture.tenantTable(fixture.firstCabinet(), "appointment_events");
        String secondEvents = fixture.tenantTable(fixture.secondCabinet(), "appointment_events");
        jdbc.update("INSERT INTO " + secondEvents + " SELECT * FROM " + firstEvents
            + " WHERE appointment_id = ?", appointmentId);
        jdbc.update("UPDATE " + secondEvents + " SET actor_id = ? WHERE appointment_id = ?",
            fixture.secondOwner(), appointmentId);

        JsonNode firstDetail = json(owner.get("/api/appointments/" + appointmentId), 200);
        JsonNode secondDetail = json(secondOwner.get("/api/appointments/" + appointmentId), 200);
        assertEquals("Fictional", firstDetail.get("patient").get("firstName").asText());
        assertEquals("Second", secondDetail.get("patient").get("firstName").asText());
        assertEquals(1, json(owner.get("/api/appointments/" + appointmentId
            + "/history?page=0&size=20"), 200).get("totalElements").asInt());
        assertEquals(1, json(secondOwner.get("/api/appointments/" + appointmentId
            + "/history?page=0&size=20"), 200).get("totalElements").asInt());

        Map<String, Object> forged = new LinkedHashMap<>();
        forged.put("patientId", samePatient.toString());
        forged.put("localStart", "2024-10-10T11:00");
        forged.put("durationMinutes", 30);
        forged.put("schemaName", fixture.secondCabinet().schemaName());
        error(owner.post("/api/appointments", JSON.writeValueAsString(forged)), 400, "INVALID_INPUT");
    }

    @Test
    @Order(15)
    void archivedPatientsCannotBeBookedOrRescheduledButExistingHistoryRemainsReadable() throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode existing = create(browser, patient, "2024-11-11T09:00", 30, null, null);
        jdbc.update("UPDATE " + fixture.tenantTable(fixture.firstCabinet(), "patients")
            + " SET archived_at = now() WHERE id = ?", patient);
        UUID newPatient = fixture.insertPatient(fixture.firstCabinet());
        jdbc.update("UPDATE " + fixture.tenantTable(fixture.firstCabinet(), "patients")
            + " SET archived_at = now() WHERE id = ?", newPatient);
        error(browser.post("/api/appointments", createInput(newPatient, "2024-11-11T10:00", 30,
            null, null)), 409, "PATIENT_UNAVAILABLE");
        JsonNode detail = json(browser.get("/api/appointments/" + existing.get("id").asText()), 200);
        assertEquals(patient.toString(), detail.get("patient").get("id").asText());
        error(browser.patch("/api/appointments/" + existing.get("id").asText(), JSON.writeValueAsString(
            Map.of("version", 1, "localStart", "2024-11-11T11:00"))), 409, "PATIENT_UNAVAILABLE");
        assertEquals("CANCELLED", status(browser, existing, "CANCELLED", null).get("status").asText());
    }

    @Test
    @Order(16)
    void skippedCivilDateReturnsEmptyEqualBoundariesInItsOwnCabinetZone() throws Exception
    {
        UUID owner = fixture.newOwner();
        TestFixtures.CabinetFixture cabinet = fixture.newCabinet(owner);
        AppointmentHttpFixture.Browser browser = fixture.login(owner);
        json(browser.put("/api/appointments/time-zone", JSON.writeValueAsString(
            Map.of("timeZone", "Pacific/Apia"))), 200);
        UUID patient = fixture.insertPatient(cabinet);
        create(browser, patient, "2011-12-29T23:55", 10, null, null);
        JsonNode page = json(browser.get("/api/appointments?date=2011-12-30&page=0&size=50"), 200);
        assertEquals(0, page.get("totalElements").asInt());
        assertEquals(page.get("dayStart").asText(), page.get("dayEnd").asText());
        assertEquals(0, page.get("content").size());
    }

    @Test
    @Order(17)
    @ExtendWith(OutputCaptureExtension.class)
    void auditFailureRollsBackAppointmentAndEventAndMapsToUnavailable(CapturedOutput console) throws Exception
    {
        AppointmentHttpFixture.Browser browser = fixture.login(fixture.owner());
        json(browser.put("/api/appointments/time-zone", JSON.writeValueAsString(Map.of("timeZone", NEW_YORK))), 200);
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        String audit = fixture.tenantTable(fixture.firstCabinet(), "audit_logs");
        String constraint = "test_appointment_http_audit_failure";
        long appointmentsBefore = count(fixture.firstCabinet(), "appointments");
        long eventsBefore = count(fixture.firstCabinet(), "appointment_events");
        long auditsBefore = count(fixture.firstCabinet(), "audit_logs");
        String schema = fixture.firstCabinet().schemaName();
        String reason = "Fictional confidential rejected appointment reason";
        jdbc.execute("ALTER TABLE " + audit + " ADD CONSTRAINT " + constraint
            + " CHECK (entity_type <> 'appointment' OR operation <> 'CREATE') NOT VALID");
        try
        {
            try (AuditFailureLogCapture capture = AuditFailureLogCapture.open())
            {
                HttpResponse<String> response = browser.post("/api/appointments", createInput(patient,
                    "2024-12-12T09:00", 30, reason, "Fictional confidential appointment notes"));
                error(response, 503, "APPOINTMENTS_UNAVAILABLE");
                assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
                String requestId = response.headers().firstValue("X-Request-ID").orElseThrow();
                assertEquals(requestId, UUID.fromString(requestId).toString());
                UUID rejected = capture.assertRolledBack(requestId, "23514", "operation=CREATE",
                    "cabinetId=" + fixture.firstCabinet().cabinetId(), "schema=" + schema,
                    "actorId=" + fixture.owner(), "actorRole=OWNER", "entityType=appointment",
                    "constraint=" + constraint, "table=audit_logs", "exceptionClass=org.postgresql.util.PSQLException");
                var context = capture.event(requestId, "APPOINTMENT_WRITE_FAILED", "stage=AUDIT_INSERT",
                    "entityId=" + rejected, "patientId=" + patient, reason, "Fictional confidential appointment notes");
                assertNull(context.getThrowableProxy(), "The JDBC boundary owns the failure stack");
                assertEquals(appointmentsBefore, count(fixture.firstCabinet(), "appointments"));
                assertEquals(eventsBefore, count(fixture.firstCabinet(), "appointment_events"));
                assertEquals(auditsBefore, count(fixture.firstCabinet(), "audit_logs"));
                DiagnosticRouteAssertions.assertPostgresFailure(console.getOut(),
                    java.nio.file.Path.of("target", "wp2-http", "diagnostics.log"), requestId,
                    capture.event(requestId, "AUDIT_INSERT_FAILED", "stage=EXECUTE"), context,
                    capture.event(requestId, "AUDIT_TRANSACTION_COMPLETED", "outcome=ROLLED_BACK"));
            }
        } finally
        {
            jdbc.execute("ALTER TABLE " + audit + " DROP CONSTRAINT " + constraint);
        }
        JsonNode successful = create(browser, patient, "2024-12-12T09:00", 30, null, null);
        UUID appointmentId = UUID.fromString(successful.get("id").asText());
        assertEquals(auditsBefore + 1, count(fixture.firstCabinet(), "audit_logs"));
        assertEquals(1, auditCount("appointment", appointmentId, "CREATE"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + audit
            + " WHERE entity_id = ? AND cabinet_id = ? AND user_id = ? AND user_role = 'OWNER'"
            + " AND user_agent IS NULL", Integer.class,
            appointmentId, fixture.firstCabinet().cabinetId(), fixture.owner()));
        assertAuditValueFree(appointmentId, "CREATE");
    }

    @Test
    @Order(18)
    void incompleteCabinetFailsClosedAcrossAllAppointmentEndpoints() throws Exception
    {
        UUID owner = fixture.newOwner();
        TestFixtures.CabinetFixture cabinet = fixture.newIncompleteCabinet(owner);
        UUID patient = fixture.insertPatient(cabinet);
        AppointmentHttpFixture.Browser browser = fixture.login(owner);
        String appointment = "/api/appointments/" + UUID.randomUUID();
        error(browser.get("/api/appointments/context"), 503, "APPOINTMENTS_UNAVAILABLE");
        error(browser.put("/api/appointments/time-zone", "{\"timeZone\":\"UTC\"}"),
            503, "APPOINTMENTS_UNAVAILABLE");
        error(browser.get("/api/appointments?date=2024-01-01"), 503, "APPOINTMENTS_UNAVAILABLE");
        error(browser.post("/api/appointments", createInput(patient, "2024-01-01T09:00", 30, null, null)),
            503, "APPOINTMENTS_UNAVAILABLE");
        error(browser.get(appointment), 503, "APPOINTMENTS_UNAVAILABLE");
        error(browser.patch(appointment, "{\"version\":1}"), 503, "APPOINTMENTS_UNAVAILABLE");
        error(browser.patch(appointment + "/status", "{\"version\":1,\"status\":\"CANCELLED\"}"),
            503, "APPOINTMENTS_UNAVAILABLE");
        error(browser.get(appointment + "/history"), 503, "APPOINTMENTS_UNAVAILABLE");
        assertEquals("7", jdbc.queryForObject("SELECT version FROM "
            + fixture.tenantTable(cabinet, "flyway_schema_history_tenant")
            + " WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1", String.class));
    }

    @Test
    @Order(19)
    void foreignOnlyAndUnknownTargetsReturnIdenticalSafeNotFoundWithoutSideEffects() throws Exception
    {
        AppointmentHttpFixture.Browser owner = fixture.login(fixture.owner());
        AppointmentHttpFixture.Browser secondOwner = fixture.login(fixture.secondOwner());
        UUID foreignPatient = fixture.insertPatient(fixture.secondCabinet());
        JsonNode foreign = create(secondOwner, foreignPatient, "2025-01-13T09:00", 30,
            "Fictional confidential foreign reason", "Fictional confidential foreign notes");
        UUID foreignAppointment = UUID.fromString(foreign.get("id").asText());
        UUID unknownPatient = UUID.randomUUID();
        UUID unknownAppointment = UUID.randomUUID();
        assertEquals(0, count(fixture.firstCabinet(), "patients", foreignPatient));
        assertEquals(1, count(fixture.secondCabinet(), "patients", foreignPatient));
        assertEquals(0, count(fixture.firstCabinet(), "appointments", foreignAppointment));
        assertEquals(1, count(fixture.secondCabinet(), "appointments", foreignAppointment));
        for (TestFixtures.CabinetFixture cabinet : List.of(fixture.firstCabinet(), fixture.secondCabinet()))
        {
            assertEquals(0, count(cabinet, "patients", unknownPatient));
            assertEquals(0, count(cabinet, "appointments", unknownAppointment));
        }
        Map<String, List<String>> firstBefore = appointmentState(fixture.firstCabinet());
        Map<String, List<String>> secondBefore = appointmentState(fixture.secondCabinet());

        JsonNode patientError = error(owner.post("/api/appointments", createInput(foreignPatient,
            "2025-01-13T10:00", 30, null, null)), 404, "PATIENT_NOT_FOUND");
        assertEquals("Patient not found.", patientError.get("message").asText());
        assertEquals(patientError, error(owner.post("/api/appointments", createInput(unknownPatient,
            "2025-01-13T10:00", 30, null, null)), 404, "PATIENT_NOT_FOUND"));

        String foreignPath = "/api/appointments/" + foreignAppointment;
        String unknownPath = "/api/appointments/" + unknownAppointment;
        JsonNode appointmentError = error(owner.get(foreignPath), 404, "APPOINTMENT_NOT_FOUND");
        assertEquals("Appointment not found.", appointmentError.get("message").asText());
        assertEquals(appointmentError, error(owner.get(unknownPath), 404, "APPOINTMENT_NOT_FOUND"));
        assertEquals(error(owner.get(foreignPath + "/history?page=0&size=20"), 404, "APPOINTMENT_NOT_FOUND"),
            error(owner.get(unknownPath + "/history?page=0&size=20"), 404, "APPOINTMENT_NOT_FOUND"));
        String edit = JSON.writeValueAsString(Map.of("version", 1, "reason", "Fictional rejected edit"));
        assertEquals(error(owner.patch(foreignPath, edit), 404, "APPOINTMENT_NOT_FOUND"),
            error(owner.patch(unknownPath, edit), 404, "APPOINTMENT_NOT_FOUND"));
        String cancellation = JSON.writeValueAsString(Map.of("version", 1, "status", "CANCELLED"));
        assertEquals(error(owner.patch(foreignPath + "/status", cancellation), 404, "APPOINTMENT_NOT_FOUND"),
            error(owner.patch(unknownPath + "/status", cancellation), 404, "APPOINTMENT_NOT_FOUND"));

        assertEquals(firstBefore, appointmentState(fixture.firstCabinet()));
        assertEquals(secondBefore, appointmentState(fixture.secondCabinet()));
    }

    @Test
    @Order(20)
    void twoAvailableCabinetsRejectAllAppointmentReadsAndWritesWithoutSideEffects() throws Exception
    {
        AppointmentHttpFixture.Browser owner = fixture.login(fixture.owner());
        UUID patient = fixture.insertPatient(fixture.firstCabinet());
        JsonNode existing = create(owner, patient, "2025-02-14T09:00", 30, null, null);
        UUID ambiguousOwner = fixture.newOwner();
        fixture.addMembership(fixture.firstCabinet(), ambiguousOwner, "OWNER", "DOCTOR");
        fixture.addMembership(fixture.secondCabinet(), ambiguousOwner, "OWNER", "DOCTOR");
        assertEquals(2L, jdbc.queryForObject("SELECT count(DISTINCT c.id) FROM "
            + fixture.platformTable("cabinet_memberships") + " m JOIN " + fixture.platformTable("cabinets")
            + " c ON c.id = m.cabinet_id WHERE m.user_id = ? AND m.status = 'ACTIVE' AND m.revoked_at IS NULL"
            + " AND c.provisioning_status = 'ACTIVE' AND c.administrative_status = 'AVAILABLE'",
            Long.class, ambiguousOwner));
        AppointmentHttpFixture.Browser ambiguous = fixture.login(ambiguousOwner);
        Map<String, List<String>> firstBefore = appointmentState(fixture.firstCabinet());
        Map<String, List<String>> secondBefore = appointmentState(fixture.secondCabinet());
        String appointmentPath = "/api/appointments/" + existing.get("id").asText();

        error(ambiguous.get("/api/appointments/context"), 409, "CABINET_SELECTION_REQUIRED");
        error(ambiguous.get("/api/appointments?date=2025-02-14&page=0&size=20"),
            409, "CABINET_SELECTION_REQUIRED");
        error(ambiguous.get(appointmentPath), 409, "CABINET_SELECTION_REQUIRED");
        error(ambiguous.get(appointmentPath + "/history?page=0&size=20"), 409, "CABINET_SELECTION_REQUIRED");
        error(ambiguous.put("/api/appointments/time-zone", "{\"timeZone\":\"UTC\"}"),
            409, "CABINET_SELECTION_REQUIRED");
        error(ambiguous.post("/api/appointments", createInput(patient, "2025-02-14T10:00", 30, null, null)),
            409, "CABINET_SELECTION_REQUIRED");
        error(ambiguous.patch(appointmentPath, JSON.writeValueAsString(Map.of(
            "version", 1, "reason", "Fictional rejected ambiguous edit"))), 409, "CABINET_SELECTION_REQUIRED");
        error(ambiguous.patch(appointmentPath + "/status", "{\"version\":1,\"status\":\"CANCELLED\"}"),
            409, "CABINET_SELECTION_REQUIRED");

        assertEquals(firstBefore, appointmentState(fixture.firstCabinet()));
        assertEquals(secondBefore, appointmentState(fixture.secondCabinet()));
    }

    private Map<String, List<String>> appointmentState(TestFixtures.CabinetFixture cabinet)
    {
        Map<String, List<String>> state = new LinkedHashMap<>();
        for (String table : List.of("agenda_settings", "appointments", "appointment_events", "audit_logs"))
        {
            state.put(table, jdbc.queryForList("SELECT to_jsonb(row_state)::text FROM "
                + fixture.tenantTable(cabinet, table) + " row_state ORDER BY id", String.class));
        }
        return state;
    }

    private JsonNode create(AppointmentHttpFixture.Browser browser, UUID patient, String localStart,
                            int duration, String reason, String notes) throws Exception
    {
        return json(browser.post("/api/appointments", createInput(patient, localStart, duration, reason, notes)), 201);
    }

    private JsonNode status(AppointmentHttpFixture.Browser browser, JsonNode appointment, String status,
                            String cancellationReason) throws Exception
    {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("version", appointment.get("version").asInt());
        input.put("status", status);
        if (cancellationReason != null)
        {
            input.put("cancellationReason", cancellationReason);
        }
        return json(browser.patch("/api/appointments/" + appointment.get("id").asText() + "/status",
            JSON.writeValueAsString(input)), 200);
    }

    private static String createInput(UUID patient, String localStart, int duration, String reason,
                                      String notes) throws Exception
    {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("patientId", patient.toString());
        input.put("localStart", localStart);
        input.put("durationMinutes", duration);
        if (reason != null)
        {
            input.put("reason", reason);
        }
        if (notes != null)
        {
            input.put("notes", notes);
        }
        return JSON.writeValueAsString(input);
    }

    private static String createInputWithOffset(UUID patient, String localStart, String offset, int duration)
        throws Exception
    {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("patientId", patient.toString());
        input.put("localStart", localStart);
        input.put("utcOffset", offset);
        input.put("durationMinutes", duration);
        return JSON.writeValueAsString(input);
    }

    private void updatePatientIdentity(UUID patient)
    {
        String patients = fixture.tenantTable(fixture.firstCabinet(), "patients");
        jdbc.update("UPDATE " + patients + " SET legal_given_name = 'Updated', legal_family_name = 'Identity',"
            + " updated_at = now() WHERE id = ?", patient);
        jdbc.update("INSERT INTO " + fixture.tenantTable(fixture.firstCabinet(), "patient_contacts")
            + " (id, patient_id, contact_type, value, value_normalized, is_primary_for_type,"
            + " preferred_for_communications, validation_status, is_current, created_at)"
            + " VALUES (?, ?, 'PHONE', '+1 (212) 555-0123', '+12125550123', true, true, 'VERIFIED', true, now())",
            UUID.randomUUID(), patient);
    }

    private void assertAuditValueFree(UUID id, String operation)
    {
        Map<String, Object> audit = jdbc.queryForMap("SELECT previous_values, new_values, changed_fields, metadata"
            + " FROM " + fixture.tenantTable(fixture.firstCabinet(), "audit_logs")
            + " WHERE entity_type = 'appointment' AND entity_id = ? AND operation = ?", id, operation);
        assertTrue(audit.values().stream().allMatch(value -> value == null));
    }

    private long auditCount(String type, UUID id, String operation)
    {
        return jdbc.queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(fixture.firstCabinet(), "audit_logs")
            + " WHERE entity_type = ? AND entity_id = ? AND operation = ?", Long.class, type, id, operation);
    }

    private long count(TestFixtures.CabinetFixture cabinet, String table)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + fixture.tenantTable(cabinet, table), Long.class);
    }

    private long count(TestFixtures.CabinetFixture cabinet, String table, UUID id)
    {
        String column = "appointment_events".equals(table) ? "appointment_id" : "id";
        return jdbc.queryForObject("SELECT count(*) FROM " + fixture.tenantTable(cabinet, table)
            + " WHERE " + column + " = ?", Long.class, id);
    }

    private static JsonNode json(HttpResponse<String> response, int status)
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    private static JsonNode error(HttpResponse<String> response, int status, String code)
    {
        JsonNode body = HttpErrorContract.businessFields(response, json(response, status));
        assertEquals(code, body.get("code").asText());
        assertFalse(response.body().contains("Fictional confidential"));
        assertFalse(response.body().contains("private first"));
        return body;
    }
}

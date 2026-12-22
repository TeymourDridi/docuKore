package com.docukore.cabinet.appointment;

import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestConstructor;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compatibility of the existing signed patient deletion flow with restrictive appointment history. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppointmentPatientDeletionCompatibilityTest extends SharedSpringBootTest
{
    /** Invocation-owned platform and all tenant schema allocation receipts. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("appointment_delete");
    /** Fictional request/response codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Real session and test-owned fixture composition. */
    private final AppointmentHttpFixture fixture;
    /** Fixture-owner SQL access for exact rows and lock observations. */
    private final JdbcTemplate jdbc;
    /** Matching sole owner of the current independently allocated cabinet. */
    private UUID freshOwner;
    /** Observed backend waiters distinguish consecutive requests without sleeps. */
    private final java.util.Set<Integer> observedWaiters = new java.util.HashSet<>();

    AppointmentPatientDeletionCompatibilityTest(@LocalServerPort int port, HikariDataSource dataSource,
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
    void closeOwnedFixtures()
    {
        fixture.close();
        PLATFORM.close();
    }

    @Test
    void anOldSignedPreviewCannotDeletePatientsWithAnyAppointmentStatus() throws Exception
    {
        var cabinet = newCabinet();
        var browser = fixture.login(freshOwner);
        json(browser.put("/api/appointments/time-zone", "{\"timeZone\":\"UTC\"}"), 200);

        for (String status : List.of("SCHEDULED", "CANCELLED", "COMPLETED"))
        {
            UUID patient = fixture.insertPatient(cabinet);
            ClinicalRows clinical = addClinicalRows(cabinet, patient);
            String token = token(browser.get(patientPath(patient) + "/deletion-impact"));
            JsonNode appointment = create(browser, patient, status);
            if ("CANCELLED".equals(status))
            {
                appointment = changeStatus(browser, appointment, "CANCELLED");
            } else if ("COMPLETED".equals(status))
            {
                appointment = changeStatus(browser, appointment, "ARRIVED");
                appointment = changeStatus(browser, appointment, "IN_PROGRESS");
                appointment = changeStatus(browser, appointment, "COMPLETED");
            }
            UUID appointmentId = UUID.fromString(appointment.get("id").asString());
            long auditBefore = countFor(cabinet, "audit_logs", "entity_id", patient);
            HttpResponse<String> rejected = browser.delete(patientPath(patient), token, true);
            assertEquals(409, rejected.statusCode());
            assertEquals("PATIENT_HAS_APPOINTMENTS", JSON.readTree(rejected.body()).get("code").asString());
            assertTrue(rejected.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
            assertFalse(rejected.body().contains("appointments_patient_fk"));
            assertFalse(rejected.body().contains(patient.toString()));

            assertEquals(1, countFor(cabinet, "patients", "id", patient));
            assertClinicalRowsRemain(cabinet, patient, clinical);
            assertEquals(1, countFor(cabinet, "appointments", "id", appointmentId));
            assertEquals(status, jdbc.queryForObject("SELECT status FROM " + table(cabinet, "appointments")
                + " WHERE id = ?", String.class, appointmentId));
            assertEquals(appointment.get("version").asLong(),
                countFor(cabinet, "appointment_events", "appointment_id", appointmentId));
            assertEquals(auditBefore, countFor(cabinet, "audit_logs", "entity_id", patient));
            assertEquals(0, countDeleteAudits(cabinet, patient, appointmentId, clinical));
        }
    }

    @Test
    void patientWithoutAppointmentHistoryCanStillBeDeleted() throws Exception
    {
        var cabinet = newCabinet();
        var browser = fixture.login(freshOwner);
        UUID patient = fixture.insertPatient(cabinet);
        ClinicalRows clinical = addClinicalRows(cabinet, patient);
        String confirmation = token(browser.get(patientPath(patient) + "/deletion-impact"));
        deleted(browser.delete(patientPath(patient), confirmation, true));
        assertEquals(0, countFor(cabinet, "patients", "id", patient));
        assertEquals(0, countFor(cabinet, "consultations", "id", clinical.consultation()));
        assertEquals(0, countFor(cabinet, "patient_allergies", "id", clinical.allergy()));
        assertEquals(0, countFor(cabinet, "patient_conditions", "id", clinical.condition()));
        assertEquals(0, countFor(cabinet, "patient_medical_alerts", "id", clinical.alert()));
        assertEquals(5, countDeleteAudits(cabinet, patient, UUID.randomUUID(), clinical));
    }

    @Test
    void tenantWithoutAppointmentsRetainsPatientDeletion() throws Exception
    {
        freshOwner = fixture.newOwner();
        var cabinet = fixture.newCabinetWithoutAppointments(freshOwner);
        var browser = fixture.login(freshOwner);
        UUID patient = fixture.insertPatient(cabinet);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM information_schema.tables"
            + " WHERE table_schema = ? AND table_name = 'appointments'", Long.class, cabinet.schemaName()));
        String confirmation = token(browser.get(patientPath(patient) + "/deletion-impact"));
        deleted(browser.delete(patientPath(patient), confirmation, true));
        assertEquals(0, countFor(cabinet, "patients", "id", patient));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, "audit_logs")
            + " WHERE entity_type = 'patient' AND entity_id = ? AND operation = 'DELETE'", Long.class, patient));
    }

    @Test
    void deletionQueuedFirstCommitsAndWaitingAppointmentCreationCannotOrphan() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        var deleting = fixture.login(freshOwner);
        json(owner.put("/api/appointments/time-zone", "{\"timeZone\":\"UTC\"}"), 200);
        UUID patient = fixture.insertPatient(cabinet);
        String confirmation = token(deleting.get(patientPath(patient) + "/deletion-impact"));
        String createBody = createBody(patient, "2035-01-02T09:00");
        Future<HttpResponse<String>> deletion;
        Future<HttpResponse<String>> creation;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int gatePid = lockPatient(gate, cabinet, patient);
                deletion = executor.submit(() -> deleting.delete(patientPath(patient), confirmation, true));
                int deletionPid = awaitBlocked(gatePid, deletion);
                creation = executor.submit(() -> owner.post("/api/appointments", createBody));
                awaitBlocked(deletionPid, creation);
            } finally
            {
                gate.rollback();
            }
            deleted(deletion.get(25, TimeUnit.SECONDS));
            error(creation.get(25, TimeUnit.SECONDS), 404, "PATIENT_NOT_FOUND");
        }
        assertEquals(0, countFor(cabinet, "patients", "id", patient));
        assertEquals(0, countFor(cabinet, "appointments", "patient_id", patient));
        assertEquals(0, countFor(cabinet, "appointment_events", "appointment_id", null));
        assertEquals(0, countAppointmentCreateAudit(cabinet, patient));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, "audit_logs")
            + " WHERE entity_type = 'patient' AND entity_id = ? AND operation = 'DELETE'", Long.class, patient));
    }

    @Test
    void creationQueuedFirstPersistsAndRestrictiveDeletionRollsBack() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        var deleting = fixture.login(freshOwner);
        json(owner.put("/api/appointments/time-zone", "{\"timeZone\":\"UTC\"}"), 200);
        UUID patient = fixture.insertPatient(cabinet);
        String confirmation = token(deleting.get(patientPath(patient) + "/deletion-impact"));
        Future<HttpResponse<String>> creation;
        Future<HttpResponse<String>> deletion;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int gatePid = lockPatient(gate, cabinet, patient);
                creation = executor.submit(() -> owner.post("/api/appointments", createBody(patient,
                    "2035-02-03T09:00")));
                awaitBlocked(gatePid, creation);
                deletion = executor.submit(() -> deleting.delete(patientPath(patient), confirmation, true));
                awaitBlocked(gatePid, deletion);
            } finally
            {
                gate.rollback();
            }
            JsonNode booked = json(creation.get(25, TimeUnit.SECONDS), 201);
            HttpResponse<String> rejected = deletion.get(25, TimeUnit.SECONDS);
            assertEquals(409, rejected.statusCode());
            assertEquals("PATIENT_HAS_APPOINTMENTS", JSON.readTree(rejected.body()).get("code").asString());
            assertTrue(rejected.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
            assertFalse(rejected.body().contains(patient.toString()));
            assertEquals(patient.toString(), booked.get("patient").get("id").asString());
            UUID appointment = UUID.fromString(booked.get("id").asString());
            assertEquals(1, countFor(cabinet, "patients", "id", patient));
            assertEquals(1, countFor(cabinet, "appointments", "id", appointment));
            assertEquals(1, countFor(cabinet, "appointment_events", "appointment_id", appointment));
            assertEquals(1, countAppointmentCreateAudit(cabinet, appointment));
            assertEquals(0, countDeleteAudits(cabinet, patient, appointment, ClinicalRows.empty()));
        }
    }

    private TestFixtures.CabinetFixture newCabinet()
    {
        freshOwner = fixture.newOwner();
        observedWaiters.clear();
        return fixture.newCabinet(freshOwner);
    }

    private ClinicalRows addClinicalRows(TestFixtures.CabinetFixture cabinet, UUID patient)
    {
        UUID consultation = UUID.randomUUID();
        UUID allergy = UUID.randomUUID();
        UUID condition = UUID.randomUUID();
        UUID alert = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(cabinet, "consultations")
            + " (id, patient_id, consultation_date, note, created_at, updated_at)"
            + " VALUES (?, ?, now(), 'Fictional consultation', now(), now())", consultation, patient);
        jdbc.update("INSERT INTO " + table(cabinet, "patient_allergies")
            + " (id, patient_id, allergen_type, allergen_name, reaction_severity, is_active, created_at,"
            + " updated_at, created_by) VALUES (?, ?, 'DRUG', 'Fictional allergen', 'MILD', false,"
            + " now(), now(), ?)", allergy, patient, fixture.owner());
        jdbc.update("INSERT INTO " + table(cabinet, "patient_conditions")
            + " (id, patient_id, condition_name, is_active, created_at, updated_at, created_by)"
            + " VALUES (?, ?, 'Fictional condition', false, now(), now(), ?)", condition, patient, fixture.owner());
        jdbc.update("INSERT INTO " + table(cabinet, "patient_medical_alerts")
            + " (id, patient_id, alert_type, alert_description, severity, effective_from, is_active,"
            + " created_at, created_by) VALUES (?, ?, 'OTHER', 'Fictional alert', 'INFO', now(), false,"
            + " now(), ?)", alert, patient, fixture.owner());
        return new ClinicalRows(consultation, allergy, condition, alert);
    }

    private void assertClinicalRowsRemain(TestFixtures.CabinetFixture cabinet, UUID patient, ClinicalRows rows)
    {
        assertEquals(1, countFor(cabinet, "consultations", "id", rows.consultation()));
        assertEquals(1, countFor(cabinet, "patient_allergies", "id", rows.allergy()));
        assertEquals(1, countFor(cabinet, "patient_conditions", "id", rows.condition()));
        assertEquals(1, countFor(cabinet, "patient_medical_alerts", "id", rows.alert()));
        assertEquals(1, countFor(cabinet, "consultations", "patient_id", patient));
        assertEquals(1, countFor(cabinet, "patient_allergies", "patient_id", patient));
        assertEquals(1, countFor(cabinet, "patient_conditions", "patient_id", patient));
        assertEquals(1, countFor(cabinet, "patient_medical_alerts", "patient_id", patient));
    }

    private JsonNode create(AppointmentHttpFixture.Browser browser, UUID patient, String status) throws Exception
    {
        JsonNode appointment = json(browser.post("/api/appointments", createBody(patient,
            switch (status)
            {
                case "CANCELLED" -> "2024-01-02T10:00";
                case "COMPLETED" -> "2024-01-02T11:00";
                default -> "2024-01-02T09:00";
            })), 201);
        return appointment;
    }

    private JsonNode changeStatus(AppointmentHttpFixture.Browser browser, JsonNode appointment, String status)
        throws Exception
    {
        long version = appointment.get("version").asLong();
        UUID id = UUID.fromString(appointment.get("id").asString());
        return json(browser.patch("/api/appointments/" + id + "/status",
            JSON.writeValueAsString(Map.of("version", version, "status", status))), 200);
    }

    private String token(HttpResponse<String> response) throws Exception
    {
        JsonNode impact = json(response, 200);
        return impact.get("confirmationToken").asString();
    }

    private String createBody(UUID patient, String localStart) throws Exception
    {
        return JSON.writeValueAsString(Map.of("patientId", patient.toString(), "localStart", localStart,
            "durationMinutes", 30));
    }

    private int lockPatient(Connection gate, TestFixtures.CabinetFixture cabinet, UUID patient) throws SQLException
    {
        try (var statement = gate.prepareStatement("SELECT pg_catalog.pg_backend_pid() FROM "
            + table(cabinet, "patients") + " WHERE id = ? FOR UPDATE"))
        {
            statement.setObject(1, patient);
            try (var rows = statement.executeQuery())
            {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    private int awaitBlocked(int blockerPid, Future<HttpResponse<String>> response) throws Exception
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline)
        {
            List<Integer> blocked = jdbc.queryForList("WITH RECURSIVE blocked(pid) AS ("
                + " SELECT pid FROM pg_catalog.pg_stat_activity WHERE datname = current_database()"
                + " AND ? = ANY(pg_catalog.pg_blocking_pids(pid)) UNION"
                + " SELECT a.pid FROM pg_catalog.pg_stat_activity a JOIN blocked b"
                + " ON b.pid = ANY(pg_catalog.pg_blocking_pids(a.pid))"
                + " WHERE a.datname = current_database()) SELECT pid FROM blocked",
                Integer.class, blockerPid);
            for (int pid : blocked)
            {
                if (observedWaiters.add(pid))
                {
                    return pid;
                }
            }
            if (response.isDone())
            {
                throw new AssertionError("Patient HTTP request completed before its expected PostgreSQL lock wait");
            }
            Thread.yield();
        }
        throw new AssertionError("Patient HTTP request did not reach the expected PostgreSQL lock wait");
    }

    private long countFor(TestFixtures.CabinetFixture cabinet, String table, String column, UUID id)
    {
        if (id == null)
        {
            return jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, table), Long.class);
        }
        return jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, table) + " WHERE " + column
            + " = ?", Long.class, id);
    }

    private long countDeleteAudits(TestFixtures.CabinetFixture cabinet, UUID patient, UUID appointment,
                                   ClinicalRows rows)
    {
        List<UUID> entities = List.of(patient, appointment, rows.consultation(), rows.allergy(),
            rows.condition(), rows.alert());
        return entities.stream().mapToLong(entity -> jdbc.queryForObject("SELECT count(*) FROM "
            + table(cabinet, "audit_logs") + " WHERE operation = 'DELETE' AND entity_id = ?",
            Long.class, entity)).sum();
    }

    private long countAppointmentCreateAudit(TestFixtures.CabinetFixture cabinet, UUID appointment)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, "audit_logs")
            + " WHERE entity_type = 'appointment' AND entity_id = ? AND operation = 'CREATE'", Long.class, appointment);
    }

    private String patientPath(UUID patient)
    {
        return "/api/patients/" + patient;
    }

    private String table(TestFixtures.CabinetFixture cabinet, String name)
    {
        return fixture.tenantTable(cabinet, name);
    }

    private static JsonNode json(HttpResponse<String> response, int status) throws Exception
    {
        assertEquals(status, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return JSON.readTree(response.body());
    }

    private static void error(HttpResponse<String> response, int status, String code) throws Exception
    {
        JsonNode body = json(response, status);
        assertEquals(code, body.get("code").asString());
    }

    private static void deleted(HttpResponse<String> response)
    {
        assertEquals(204, response.statusCode());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(response.body().isEmpty());
    }

    /** Exact fixture-owned clinical row identifiers retained for rollback checks.
     *
     * @param consultation fictional consultation row
     * @param allergy fictional allergy row
     * @param condition fictional condition row
     * @param alert fictional medical alert row
     */
    private record ClinicalRows(UUID consultation, UUID allergy, UUID condition, UUID alert)
    {
        static ClinicalRows empty()
        {
            return new ClinicalRows(new UUID(0, 0), new UUID(0, 0), new UUID(0, 0), new UUID(0, 0));
        }
    }
}

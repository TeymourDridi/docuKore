package com.docukore.cabinet.appointment;

import com.docukore.support.AuditFailureLogCapture;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestConstructor;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PostgreSQL lock ordering and atomic appointment lifecycle behavior through real HTTP requests. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppointmentConcurrencyIntegrationTest extends SharedSpringBootTest
{
    /** Invocation-owned platform; tenant schemas are allocated by the shared HTTP fixture. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("appointment_race");
    /** Fictional request and response codec. */
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Real session and tenant fixtures using the restricted runtime pool. */
    private final AppointmentHttpFixture fixture;
    /** Fixture-owned SQL access for setup, lock observations and durable assertions. */
    private final JdbcTemplate jdbc;
    /** Fresh owner whose sole cabinet is the cabinet created by each test. */
    private UUID freshOwner;
    /** Observed request backends keep consecutive lock waits distinct without timing assumptions. */
    private final java.util.Set<Integer> observedWaiters = new java.util.HashSet<>();

    AppointmentConcurrencyIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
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
    void overlappingCreatesCommitOnceAndAdjacentCreateRemainsValid() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        UUID firstPatient = fixture.insertPatient(cabinet);
        UUID secondPatient = fixture.insertPatient(cabinet);
        UUID adjacentPatient = fixture.insertPatient(cabinet);
        selectZone(owner, "UTC");
        String firstBody = createBody(firstPatient, "2034-01-02T09:00", 30, null);
        String secondBody = createBody(secondPatient, "2034-01-02T09:15", 30, null);
        Future<HttpResponse<String>> first;
        Future<HttpResponse<String>> second;
        boolean firstWon;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockSettings(gate, cabinet);
                first = executor.submit(() -> owner.post("/api/appointments", firstBody));
                awaitBlocked(blocker, first);
                second = executor.submit(() -> owner.post("/api/appointments", secondBody));
                awaitBlocked(blocker, second);
            } finally
            {
                gate.rollback();
            }
            HttpResponse<String> one = first.get(25, TimeUnit.SECONDS);
            HttpResponse<String> two = second.get(25, TimeUnit.SECONDS);
            assertEquals(1, successes(one, two));
            assertEquals(1, conflicts(one, two));
            firstWon = one.statusCode() == 201;
        }
        assertEquals(1, count(cabinet, "appointments"));
        assertEquals(1, count(cabinet, "appointment_events"));
        String winningStart = firstWon ? "2034-01-02T09:00" : "2034-01-02T09:15";
        String adjacentStart = winningStart.equals("2034-01-02T09:00")
            ? "2034-01-02T08:30" : "2034-01-02T09:45";
        HttpResponse<String> adjacent = owner.post("/api/appointments",
            createBody(adjacentPatient, adjacentStart, 30, null));
        assertEquals(201, adjacent.statusCode());
        assertEquals(2, count(cabinet, "appointments"));
    }

    @Test
    void simultaneousReschedulesUseTheDatabaseExclusionConstraint() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID firstPatient = fixture.insertPatient(cabinet);
        UUID secondPatient = fixture.insertPatient(cabinet);
        JsonNode first = create(owner, firstPatient, "2034-02-03T09:00");
        JsonNode second = create(owner, secondPatient, "2034-02-03T10:00");
        UUID firstId = UUID.fromString(first.get("id").asString());
        UUID secondId = UUID.fromString(second.get("id").asString());
        Future<HttpResponse<String>> firstMove;
        Future<HttpResponse<String>> secondMove;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockAppointment(gate, cabinet, firstId);
                lockAppointment(gate, cabinet, secondId);
                firstMove = executor.submit(() -> owner.patch("/api/appointments/" + firstId,
                    patchBody(1, "2034-02-03T11:00", "first move")));
                awaitBlocked(blocker, firstMove);
                secondMove = executor.submit(() -> owner.patch("/api/appointments/" + secondId,
                    patchBody(1, "2034-02-03T11:00", "second move")));
                awaitBlocked(blocker, secondMove);
            } finally
            {
                gate.rollback();
            }
            HttpResponse<String> one = firstMove.get(25, TimeUnit.SECONDS);
            HttpResponse<String> two = secondMove.get(25, TimeUnit.SECONDS);
            assertEquals(1, successes(one, two));
            assertEquals(1, conflicts(one, two));
        }
        assertEquals(3, count(cabinet, "appointment_events"));
        assertEquals(2, count(cabinet, "appointments"));
    }

    @Test
    void sameVersionUpdatesSerializeAndOnlyOneCanCommit() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID patient = fixture.insertPatient(cabinet);
        JsonNode created = create(owner, patient, "2034-03-04T09:00");
        UUID id = UUID.fromString(created.get("id").asString());
        Future<HttpResponse<String>> first;
        Future<HttpResponse<String>> second;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockAppointment(gate, cabinet, id);
                first = executor.submit(() -> owner.patch("/api/appointments/" + id,
                    JSON.writeValueAsString(Map.of("version", 1, "reason", "first edit"))));
                awaitBlocked(blocker, first);
                second = executor.submit(() -> owner.patch("/api/appointments/" + id,
                    JSON.writeValueAsString(Map.of("version", 1, "reason", "second edit"))));
                awaitBlocked(blocker, second);
            } finally
            {
                gate.rollback();
            }
            HttpResponse<String> one = first.get(25, TimeUnit.SECONDS);
            HttpResponse<String> two = second.get(25, TimeUnit.SECONDS);
            assertEquals(1, successes(one, two));
            assertEquals(1, staleResponses(one, two));
        }
        assertEquals(2, jdbc.queryForObject("SELECT version FROM " + table(cabinet, "appointments")
            + " WHERE id = ?", Long.class, id));
        assertEquals(2, countFor(cabinet, "appointment_events", "appointment_id", id));
        assertEquals(1, auditCount(cabinet, id, "UPDATE"));
    }

    @Test
    void cancellationAndRescheduleShareOneOptimisticVersion() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID patient = fixture.insertPatient(cabinet);
        JsonNode created = create(owner, patient, "2034-04-05T09:00");
        UUID id = UUID.fromString(created.get("id").asString());
        Future<HttpResponse<String>> cancellation;
        Future<HttpResponse<String>> reschedule;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockAppointment(gate, cabinet, id);
                cancellation = executor.submit(() -> owner.patch("/api/appointments/" + id + "/status",
                    "{\"version\":1,\"status\":\"CANCELLED\"}"));
                awaitBlocked(blocker, cancellation);
                reschedule = executor.submit(() -> owner.patch("/api/appointments/" + id,
                    patchBody(1, "2034-04-05T10:00", "rescheduled")));
                awaitBlocked(blocker, reschedule);
            } finally
            {
                gate.rollback();
            }
            HttpResponse<String> cancelled = cancellation.get(25, TimeUnit.SECONDS);
            HttpResponse<String> moved = reschedule.get(25, TimeUnit.SECONDS);
            assertEquals(1, successes(cancelled, moved));
            assertEquals(1, staleResponses(cancelled, moved));
        }
        assertEquals(2, jdbc.queryForObject("SELECT version FROM " + table(cabinet, "appointments")
            + " WHERE id = ?", Long.class, id));
        assertEquals(2, countFor(cabinet, "appointment_events", "appointment_id", id));
        assertEquals(1, auditCount(cabinet, id, "UPDATE"));
    }

    @Test
    void bookingWinsTimezoneCorrectionRaceAndLocksTheZone() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID patient = fixture.insertPatient(cabinet);
        Future<HttpResponse<String>> create;
        Future<HttpResponse<String>> correction;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockSettings(gate, cabinet);
                create = executor.submit(() -> owner.post("/api/appointments",
                    createBody(patient, "2034-05-06T09:00", 30, null)));
                awaitBlocked(blocker, create);
                correction = executor.submit(() -> owner.put("/api/appointments/time-zone",
                    "{\"timeZone\":\"Europe/Paris\"}"));
                awaitBlocked(blocker, correction);
            } finally
            {
                gate.rollback();
            }
            JsonNode booked = json(create.get(25, TimeUnit.SECONDS), 201);
            assertEquals("UTC", booked.get("timeZone").asString());
            error(correction.get(25, TimeUnit.SECONDS), 409, "AGENDA_TIME_ZONE_LOCKED");
        }
        assertEquals(1, count(cabinet, "appointments"));
        assertEquals(1, count(cabinet, "appointment_events"));
    }

    @Test
    void timezoneCorrectionWinsRaceThenFirstBookingUsesCorrectedZone() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID patient = fixture.insertPatient(cabinet);
        Future<HttpResponse<String>> correction;
        Future<HttpResponse<String>> create;
        try (var executor = Executors.newFixedThreadPool(2);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockSettings(gate, cabinet);
                correction = executor.submit(() -> owner.put("/api/appointments/time-zone",
                    "{\"timeZone\":\"Europe/Paris\"}"));
                awaitBlocked(blocker, correction);
                create = executor.submit(() -> owner.post("/api/appointments",
                    createBody(patient, "2034-06-07T09:00", 30, null)));
                awaitBlocked(blocker, create);
            } finally
            {
                gate.rollback();
            }
            assertEquals("Europe/Paris", json(correction.get(25, TimeUnit.SECONDS), 200)
                .get("timeZone").asString());
            JsonNode booked = json(create.get(25, TimeUnit.SECONDS), 201);
            assertEquals("Europe/Paris", booked.get("timeZone").asString());
            assertEquals("+02:00", booked.get("utcOffset").asString());
        }
        error(owner.put("/api/appointments/time-zone", "{\"timeZone\":\"Asia/Tokyo\"}"),
            409, "AGENDA_TIME_ZONE_LOCKED");
    }

    @ParameterizedTest(name = "create permission revoked while waiting on {0}")
    @ValueSource(strings = {"settings", "patient"})
    void createRechecksRevokedWritePermissionAfterLockWait(String lockedRow) throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID patient = fixture.insertPatient(cabinet);
        UUID member = newWriteMember(cabinet);
        var browser = fixture.login(member);
        String body = createBody(patient, "2034-09-10T09:00", 30, "fictional create revocation");
        Map<String, List<String>> before = mutationState(cabinet);
        Future<HttpResponse<String>> response;
        try (var executor = Executors.newFixedThreadPool(1);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockedRow.equals("settings") ? lockSettings(gate, cabinet)
                    : lockPatient(gate, cabinet, patient);
                response = executor.submit(() -> browser.post("/api/appointments", body));
                awaitBlocked(blocker, response);
                revokeWriteGrant(cabinet, member);
            } finally
            {
                gate.rollback();
            }
            error(response.get(25, TimeUnit.SECONDS), 403, "ACCESS_DENIED");
        }
        assertEquals(before, mutationState(cabinet));
    }

    @ParameterizedTest(name = "{0} permission revoked while waiting on appointment")
    @ValueSource(strings = {"edit", "status"})
    void existingRowMutationRechecksRevokedWritePermissionAfterLockWait(String mutation) throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID patient = fixture.insertPatient(cabinet);
        UUID id = UUID.fromString(create(owner, patient, "2034-10-11T09:00").get("id").asString());
        UUID member = newWriteMember(cabinet);
        var browser = fixture.login(member);
        String endpoint = "/api/appointments/" + id + (mutation.equals("status") ? "/status" : "");
        String body = mutation.equals("status") ? "{\"version\":1,\"status\":\"CANCELLED\"}"
            : JSON.writeValueAsString(Map.of("version", 1, "reason", "fictional revoked edit"));
        Map<String, List<String>> before = mutationState(cabinet);
        Future<HttpResponse<String>> response;
        try (var executor = Executors.newFixedThreadPool(1);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockAppointment(gate, cabinet, id);
                response = executor.submit(() -> browser.patch(endpoint, body));
                awaitBlocked(blocker, response);
                revokeWriteGrant(cabinet, member);
            } finally
            {
                gate.rollback();
            }
            error(response.get(25, TimeUnit.SECONDS), 403, "ACCESS_DENIED");
        }
        assertEquals(before, mutationState(cabinet));
    }

    @Test
    void timezoneSetupRechecksRevokedOwnerAuthorityAfterLockWait() throws Exception
    {
        var cabinet = newCabinet();
        UUID coOwner = fixture.newOwner();
        fixture.addMembership(cabinet, coOwner, "OWNER", "DOCTOR");
        var browser = fixture.login(coOwner);
        Future<HttpResponse<String>> response;
        try (var executor = Executors.newFixedThreadPool(1);
             Connection gate = fixture.migratorDataSource().getConnection())
        {
            gate.setAutoCommit(false);
            try
            {
                int blocker = lockSettings(gate, cabinet);
                response = executor.submit(() -> browser.put("/api/appointments/time-zone",
                    "{\"timeZone\":\"UTC\"}"));
                awaitBlocked(blocker, response);
                revokeMembership(cabinet, coOwner);
            } finally
            {
                gate.rollback();
            }
            error(response.get(25, TimeUnit.SECONDS), 403, "ACCESS_DENIED");
        }
        assertNull(jdbc.queryForObject("SELECT time_zone FROM " + table(cabinet, "agenda_settings"),
            String.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, "audit_logs")
            + " WHERE entity_type = 'cabinet' AND operation = 'UPDATE'", Integer.class));
    }

    @Test
    void unrelatedConstraintAndMisnamedExclusionFailureAreUnavailableNotOverlap() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID checkPatient = fixture.insertPatient(cabinet);
        String appointments = table(cabinet, "appointments");
        String checkName = "test_unrelated_appointment_check";
        jdbc.execute("ALTER TABLE " + appointments + " ADD CONSTRAINT " + checkName
            + " CHECK (reason IS DISTINCT FROM 'unrelated_check_marker') NOT VALID");
        try (var logs = AuditFailureLogCapture.open())
        {
            var response = owner.post("/api/appointments", createBody(checkPatient, "2034-07-08T09:00", 30,
                "unrelated_check_marker"));
            error(response, 503, "APPOINTMENTS_UNAVAILABLE");
            assertFalse(response.body().contains(checkName) || response.body().contains("unrelated_check_marker"));
            String requestId = response.headers().firstValue("X-Request-ID").orElseThrow();
            var jdbcError = logs.event(requestId, "APPOINTMENT_JDBC_FAILED", "stage=APPOINTMENT_INSERT",
                "sqlState=23514", "constraint=" + checkName, "schema=" + cabinet.schemaName(), "INSERT INTO");
            var original = jdbcError.getThrowableProxy();
            assertNotNull(original);
            assertEquals("org.postgresql.util.PSQLException", original.getClassName());
            assertTrue(original.getMessage().contains("unrelated_check_marker"));
            assertTrue(original.getStackTraceElementProxyArray().length > 0);
            var context = logs.event(requestId, "APPOINTMENT_WRITE_FAILED", "stage=APPOINTMENT_INSERT",
                "cabinetId=" + cabinet.cabinetId(), "actorId=" + freshOwner, "patientId=" + checkPatient,
                "reason=unrelated_check_marker");
            assertNull(context.getThrowableProxy(), "The JDBC event owns the stack");
            assertEquals(0, count(cabinet, "appointments"));
        } finally
        {
            jdbc.execute("ALTER TABLE " + appointments + " DROP CONSTRAINT " + checkName);
        }

        UUID triggerPatient = fixture.insertPatient(cabinet);
        String function = quote(cabinet.schemaName()) + ".test_fake_overlap_failure";
        String trigger = "test_fake_overlap_failure";
        jdbc.execute("CREATE FUNCTION " + function + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
            + " IF NEW.reason = 'fake_overlap_marker' THEN RAISE EXCEPTION 'synthetic failure'"
            + " USING ERRCODE = '23P01', CONSTRAINT = 'not_appointments_no_overlap'; END IF;"
            + " RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON " + appointments
            + " FOR EACH ROW EXECUTE FUNCTION " + function + "()");
        try
        {
            error(owner.post("/api/appointments", createBody(triggerPatient, "2034-07-08T10:00", 30,
                "fake_overlap_marker")), 503, "APPOINTMENTS_UNAVAILABLE");
            assertEquals(0, count(cabinet, "appointments"));
            assertEquals(0, count(cabinet, "appointment_events"));
        } finally
        {
            jdbc.execute("DROP TRIGGER " + trigger + " ON " + appointments);
            jdbc.execute("DROP FUNCTION " + function + "()");
        }
    }

    @Test
    void auditInsertFailureRollsBackAppointmentAndEvent() throws Exception
    {
        var cabinet = newCabinet();
        var owner = fixture.login(freshOwner);
        selectZone(owner, "UTC");
        UUID patient = fixture.insertPatient(cabinet);
        String audit = table(cabinet, "audit_logs");
        String constraint = "test_appointment_audit_rejection";
        jdbc.execute("ALTER TABLE " + audit + " ADD CONSTRAINT " + constraint
            + " CHECK (entity_type <> 'appointment' OR operation <> 'CREATE') NOT VALID");
        try
        {
            error(owner.post("/api/appointments", createBody(patient, "2034-08-09T09:00", 30,
                "fictional audit rollback")), 503, "APPOINTMENTS_UNAVAILABLE");
            assertEquals(0, count(cabinet, "appointments"));
            assertEquals(0, count(cabinet, "appointment_events"));
            assertEquals(0, auditCount(cabinet, patient, "CREATE"));
        } finally
        {
            jdbc.execute("ALTER TABLE " + audit + " DROP CONSTRAINT " + constraint);
        }
        assertEquals(201, owner.post("/api/appointments",
            createBody(patient, "2034-08-09T09:00", 30, null)).statusCode());
    }

    private TestFixtures.CabinetFixture newCabinet()
    {
        freshOwner = fixture.newOwner();
        observedWaiters.clear();
        return fixture.newCabinet(freshOwner);
    }

    /**
     * Creates a fresh ordinary member whose only cabinet authority is an explicit write grant.
     *
     * @param cabinet tenant cabinet to which the member is added
     * @return account identifier for the new member
     */
    private UUID newWriteMember(TestFixtures.CabinetFixture cabinet)
    {
        UUID member = fixture.newOwner();
        fixture.addMembership(cabinet, member, "MEMBER", "SECRETARY");
        fixture.grant(cabinet, member, "READ_WRITE");
        return member;
    }

    /**
     * Commits revocation independently while the HTTP transaction is held behind its tenant gate.
     *
     * @param cabinet tenant cabinet containing the member grant
     * @param member account whose write grant is revoked
     * @throws SQLException if the independent revocation transaction fails
     */
    private void revokeWriteGrant(TestFixtures.CabinetFixture cabinet, UUID member) throws SQLException
    {
        UUID membership = fixture.membershipId(cabinet, member);
        try (Connection revocation = fixture.migratorDataSource().getConnection())
        {
            revocation.setAutoCommit(false);
            try (var statement = revocation.prepareStatement("UPDATE "
                + fixture.platformTable("membership_permissions")
                + " SET revoked_at = now() WHERE membership_id = ?"
                + " AND permission_code = 'READ_WRITE' AND revoked_at IS NULL"))
            {
                statement.setObject(1, membership);
                assertEquals(1, statement.executeUpdate());
            }
            revocation.commit();
        }
    }

    /**
     * Commits membership revocation independently while an owner request waits on the tenant singleton lock.
     *
     * @param cabinet tenant cabinet containing the owner membership
     * @param account account whose membership is revoked
     * @throws SQLException if the independent revocation transaction fails
     */
    private void revokeMembership(TestFixtures.CabinetFixture cabinet, UUID account) throws SQLException
    {
        UUID membership = fixture.membershipId(cabinet, account);
        try (Connection revocation = fixture.migratorDataSource().getConnection())
        {
            revocation.setAutoCommit(false);
            try (var statement = revocation.prepareStatement("UPDATE "
                + fixture.platformTable("cabinet_memberships")
                + " SET status = 'INACTIVE', revoked_at = now() WHERE id = ? AND revoked_at IS NULL"))
            {
                statement.setObject(1, membership);
                assertEquals(1, statement.executeUpdate());
            }
            revocation.commit();
        }
    }

    /**
     * Captures exact durable rows without JDBC array or JSON wrapper identity affecting equality.
     *
     * @param cabinet tenant cabinet whose mutation state is captured
     * @return sorted table snapshots for appointment rows, events and mutation audits
     */
    private Map<String, List<String>> mutationState(TestFixtures.CabinetFixture cabinet)
    {
        return Map.of("appointments", jdbc.queryForList("SELECT to_jsonb(a)::text FROM "
                + table(cabinet, "appointments") + " a ORDER BY a.id", String.class),
            "events", jdbc.queryForList("SELECT to_jsonb(e)::text FROM "
                + table(cabinet, "appointment_events") + " e ORDER BY e.id", String.class),
            "mutationAudit", jdbc.queryForList("SELECT to_jsonb(a)::text FROM "
                + table(cabinet, "audit_logs") + " a WHERE a.entity_type = 'appointment'"
                + " AND a.operation IN ('CREATE', 'UPDATE', 'DELETE') ORDER BY a.id", String.class));
    }

    private void selectZone(AppointmentHttpFixture.Browser browser, String zone) throws Exception
    {
        json(browser.put("/api/appointments/time-zone", JSON.writeValueAsString(Map.of("timeZone", zone))), 200);
    }

    private JsonNode create(AppointmentHttpFixture.Browser browser, UUID patient, String localStart) throws Exception
    {
        return json(browser.post("/api/appointments", createBody(patient, localStart, 30, null)), 201);
    }

    private static String createBody(UUID patient, String localStart, int duration, String reason) throws Exception
    {
        Map<String, Object> body = Map.of("patientId", patient.toString(), "localStart", localStart,
            "durationMinutes", duration);
        if (reason == null)
        {
            return JSON.writeValueAsString(body);
        }
        var values = new java.util.LinkedHashMap<>(body);
        values.put("reason", reason);
        return JSON.writeValueAsString(values);
    }

    private static String patchBody(long version, String localStart, String reason) throws Exception
    {
        return JSON.writeValueAsString(Map.of("version", version, "localStart", localStart, "reason", reason));
    }

    private int lockSettings(Connection gate, TestFixtures.CabinetFixture cabinet) throws SQLException
    {
        try (var statement = gate.prepareStatement("SELECT pg_catalog.pg_backend_pid() FROM "
            + table(cabinet, "agenda_settings") + " WHERE id FOR UPDATE"); var rows = statement.executeQuery())
        {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private int lockPatient(Connection gate, TestFixtures.CabinetFixture cabinet, UUID id) throws SQLException
    {
        try (var statement = gate.prepareStatement("SELECT pg_catalog.pg_backend_pid() FROM "
            + table(cabinet, "patients") + " WHERE cabinet_id = ? AND id = ? FOR UPDATE"))
        {
            statement.setObject(1, cabinet.cabinetId());
            statement.setObject(2, id);
            try (var rows = statement.executeQuery())
            {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    private int lockAppointment(Connection gate, TestFixtures.CabinetFixture cabinet, UUID id) throws SQLException
    {
        try (var statement = gate.prepareStatement("SELECT pg_catalog.pg_backend_pid() FROM "
            + table(cabinet, "appointments") + " WHERE id = ? FOR UPDATE"))
        {
            statement.setObject(1, id);
            try (var rows = statement.executeQuery())
            {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    private void awaitBlocked(int blockerPid, Future<HttpResponse<String>> response) throws Exception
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
                    return;
                }
            }
            if (response.isDone())
            {
                throw new AssertionError("Appointment HTTP request completed before its expected database lock wait");
            }
            Thread.yield();
        }
        throw new AssertionError("Appointment HTTP request did not wait behind the PostgreSQL gate");
    }

    private int successes(HttpResponse<String> first, HttpResponse<String> second)
    {
        return (first.statusCode() == 200 || first.statusCode() == 201 ? 1 : 0)
            + (second.statusCode() == 200 || second.statusCode() == 201 ? 1 : 0);
    }

    private int conflicts(HttpResponse<String> first, HttpResponse<String> second) throws Exception
    {
        return (isError(first, 409, "APPOINTMENT_CONFLICT") ? 1 : 0)
            + (isError(second, 409, "APPOINTMENT_CONFLICT") ? 1 : 0);
    }

    private int staleResponses(HttpResponse<String> first, HttpResponse<String> second) throws Exception
    {
        return (isError(first, 409, "APPOINTMENT_STALE") ? 1 : 0)
            + (isError(second, 409, "APPOINTMENT_STALE") ? 1 : 0);
    }

    private boolean isError(HttpResponse<String> response, int status, String code) throws Exception
    {
        if (response.statusCode() != status)
        {
            return false;
        }
        assertEquals(code, JSON.readTree(response.body()).get("code").asString());
        return true;
    }

    private long count(TestFixtures.CabinetFixture cabinet, String table)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, table), Long.class);
    }

    private long countFor(TestFixtures.CabinetFixture cabinet, String table, String column, UUID id)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, table) + " WHERE " + column
            + " = ?", Long.class, id);
    }

    private long auditCount(TestFixtures.CabinetFixture cabinet, UUID id, String operation)
    {
        return jdbc.queryForObject("SELECT count(*) FROM " + table(cabinet, "audit_logs")
            + " WHERE entity_type = 'appointment' AND entity_id = ? AND operation = ?", Long.class, id, operation);
    }

    private static String table(TestFixtures.CabinetFixture cabinet, String name)
    {
        return quote(cabinet.schemaName()) + "." + quote(name);
    }

    private static String quote(String identifier)
    {
        return '"' + identifier.replace("\"", "\"\"") + '"';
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
        assertFalse(response.body().contains("fictional audit rollback"));
        assertFalse(response.body().contains("fake_overlap_marker"));
    }
}

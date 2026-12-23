package com.docukore.cabinet.appointment;

import com.docukore.cabinet.access.AuthorizedCabinetAccess;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real PostgreSQL tenant-transaction coverage for AppointmentEventRepository persistence and history queries. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppointmentEventRepositoryIntegrationTest extends SharedSpringBootTest
{
    /** Fully migrated invocation-owned platform shared by this class only. */
    private static final TestFixtures.OwnedPlatform PLATFORM =
        TestFixtures.createPlatform("appointment_event_platform");
    /** Runtime pool closed before invocation-owned namespaces are removed. */
    private final HikariDataSource dataSource;
    /** Production event repository under test. */
    private final AppointmentEventRepository events;
    /** Existing association gateway that establishes the trusted tenant context. */
    private final AuthorizedCabinetAccess cabinetAccess;
    /** Actual tenant transaction manager, never a mocked transaction flag. */
    private final TransactionTemplate transactions;
    /** Migrator JDBC fixture for synthetic platform and tenant rows. */
    private final JdbcTemplate jdbc;
    /** Exact namespace receipts retained until class cleanup. */
    private final OwnedTestDatabase.Scope resources;
    /** Current owner fixture account. */
    private UUID owner;
    /** Current member fixture account. */
    private UUID member;
    /** Current cabinet and resolved tenant schema. */
    private TestFixtures.CabinetFixture cabinet;

    AppointmentEventRepositoryIntegrationTest(HikariDataSource dataSource, AppointmentEventRepository events,
        AuthorizedCabinetAccess cabinetAccess, @Qualifier("transactionManager") PlatformTransactionManager manager)
    {
        this.dataSource = dataSource;
        this.events = events;
        this.cabinetAccess = cabinetAccess;
        this.transactions = new TransactionTemplate(manager);
        this.jdbc = PLATFORM.jdbc();
        this.resources = OwnedTestDatabase.scope(PLATFORM.migratorDataSource());
    }

    @DynamicPropertySource
    static void isolatedPlatform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @BeforeEach
    void createFixture()
    {
        owner = TestFixtures.createUser(jdbc, PLATFORM.schema());
        member = TestFixtures.createUser(jdbc, PLATFORM.schema());
        cabinet = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), owner, resources);
        ensureMembership(cabinet.cabinetId(), owner, "OWNER", "DOCTOR");
        ensureMembership(cabinet.cabinetId(), member, "MEMBER", "SECRETARY");
    }

    @Test
    void repositoryRejectsMissingTrustedTenantAndMissingJoinedTenantTransaction()
    {
        UUID appointmentId = UUID.randomUUID();
        assertMissingTenantContext(() -> events.countHistory(appointmentId));
        assertMissingTenantContext(() -> events.history(appointmentId, 0, 20));
        assertMissingTenantContext(() -> asTenant(cabinet, owner, () -> events.countHistory(appointmentId)));
    }

    @Test
    void insertHistoryAndCountHistoryPreserveCompleteProjectionDescendingOrderPaginationAndTextArrays()
    {
        UUID patient = patient(cabinet, cabinet.cabinetId());
        UUID appointmentId = appointment(cabinet, patient, OffsetDateTime.parse("2025-03-15T09:00:00Z"), 30);
        Instant firstStart = Instant.parse("2025-03-15T09:00:00Z");
        Instant firstEnd = Instant.parse("2025-03-15T09:30:00Z");
        Instant secondStart = Instant.parse("2025-03-15T11:00:00Z");
        Instant secondEnd = Instant.parse("2025-03-15T11:45:00Z");
        Instant t1 = Instant.parse("2025-03-01T08:00:00Z");
        Instant t2 = Instant.parse("2025-03-02T09:30:00Z");
        Instant t3 = Instant.parse("2025-03-03T10:45:00Z");

        var created = new AppointmentEvent(UUID.randomUUID(), appointmentId, 1L, "CREATED", owner, "OWNER", t1,
            null, null, null, firstStart, firstEnd, AppointmentStatus.SCHEDULED,
            List.of("starts_at", "ends_at", "duration_minutes", "status", "reason", "notes"));
        var rescheduled = new AppointmentEvent(UUID.randomUUID(), appointmentId, 2L, "RESCHEDULED", member,
            "MEMBER", t2, firstStart, firstEnd, AppointmentStatus.SCHEDULED, secondStart, secondEnd,
            AppointmentStatus.SCHEDULED, List.of("notes", "duration_minutes", "ends_at", "starts_at"));
        var emptyFields = new AppointmentEvent(UUID.randomUUID(), appointmentId, 3L, "STATUS_CHANGED", owner,
            "OWNER", t3, secondStart, secondEnd, AppointmentStatus.SCHEDULED, secondStart, secondEnd,
            AppointmentStatus.CANCELLED, List.of());

        inTransaction(cabinet, owner, () ->
        {
            events.insertEvent(created);
            events.insertEvent(rescheduled);
            events.insertEvent(emptyFields);
            return null;
        });

        assertEquals(3L, inTransaction(cabinet, owner, () -> events.countHistory(appointmentId)));
        assertEquals(0L, inTransaction(cabinet, owner, () -> events.countHistory(UUID.randomUUID())));
        assertEquals(List.of(), inTransaction(cabinet, owner, () -> events.history(UUID.randomUUID(), 0, 20)));
        assertEquals(List.of(emptyFields, rescheduled),
            inTransaction(cabinet, owner, () -> events.history(appointmentId, 0, 2)));
        assertEquals(List.of(created),
            inTransaction(cabinet, owner, () -> events.history(appointmentId, 1, 2)));
        assertEquals(List.of(),
            inTransaction(cabinet, owner, () -> events.history(appointmentId, 2, 2)));
    }

    @Test
    void enforcesTrustedCabinetOwnershipAcrossCabinetsAndForeignPatientRows()
    {
        UUID patient = patient(cabinet, cabinet.cabinetId());
        UUID appointmentId = appointment(cabinet, patient, OffsetDateTime.parse("2025-04-10T09:00:00Z"), 30);
        Instant startsAt = Instant.parse("2025-04-10T09:00:00Z");
        Instant endsAt = Instant.parse("2025-04-10T09:30:00Z");
        Instant occurredAt = Instant.parse("2025-04-01T08:00:00Z");
        var validEvent = new AppointmentEvent(UUID.randomUUID(), appointmentId, 1L, "CREATED", owner, "OWNER",
            occurredAt, null, null, null, startsAt, endsAt, AppointmentStatus.SCHEDULED, List.of("status"));
        inTransaction(cabinet, owner, () ->
        {
            events.insertEvent(validEvent);
            return null;
        });

        assertThrows(AppointmentUnavailable.class, () -> inTransaction(cabinet, owner, () ->
        {
            events.insertEvent(new AppointmentEvent(UUID.randomUUID(), UUID.randomUUID(), 1L, "CREATED", owner,
                "OWNER", occurredAt, null, null, null, startsAt, endsAt, AppointmentStatus.SCHEDULED,
                List.of("status")));
            return null;
        }));

        UUID otherOwner = TestFixtures.createUser(jdbc, PLATFORM.schema());
        var otherCabinet = TestFixtures.createCabinet(jdbc, PLATFORM.schema(), otherOwner, resources);
        ensureMembership(otherCabinet.cabinetId(), otherOwner, "OWNER", "DOCTOR");

        assertEquals(0L, inTransaction(otherCabinet, otherOwner, () -> events.countHistory(appointmentId)));
        assertEquals(List.of(), inTransaction(otherCabinet, otherOwner, () -> events.history(appointmentId, 0, 20)));
        assertThrows(AppointmentUnavailable.class, () -> inTransaction(otherCabinet, otherOwner, () ->
        {
            events.insertEvent(new AppointmentEvent(UUID.randomUUID(), appointmentId, 2L, "EDITED", otherOwner,
                "OWNER", occurredAt, startsAt, endsAt, AppointmentStatus.SCHEDULED, startsAt, endsAt,
                AppointmentStatus.SCHEDULED, List.of("notes")));
            return null;
        }));

        UUID foreignCabinetId = UUID.randomUUID();
        UUID foreignPatient = patient(cabinet, foreignCabinetId);
        UUID foreignAppointment = appointment(cabinet, foreignPatient,
            OffsetDateTime.parse("2025-04-11T09:00:00Z"), 30);
        assertThrows(AppointmentUnavailable.class, () -> inTransaction(cabinet, owner, () ->
        {
            events.insertEvent(new AppointmentEvent(UUID.randomUUID(), foreignAppointment, 1L, "CREATED", owner,
                "OWNER", occurredAt, null, null, null, startsAt, endsAt, AppointmentStatus.SCHEDULED,
                List.of("status")));
            return null;
        }));
        jdbc.update("INSERT INTO " + table(cabinet, "appointment_events")
            + " (id, appointment_id, version, event_kind, actor_id, actor_role, occurred_at,"
            + " new_starts_at, new_ends_at, new_status, changed_fields)"
            + " VALUES (?, ?, 1, 'CREATED', ?, 'OWNER', ?, ?, ?, 'SCHEDULED', ARRAY['status']::text[])",
            UUID.randomUUID(), foreignAppointment, owner, OffsetDateTime.parse("2025-04-01T08:00:00Z"),
            OffsetDateTime.parse("2025-04-11T09:00:00Z"), OffsetDateTime.parse("2025-04-11T09:30:00Z"));
        assertEquals(0L, inTransaction(cabinet, owner, () -> events.countHistory(foreignAppointment)));
        assertEquals(List.of(), inTransaction(cabinet, owner, () -> events.history(foreignAppointment, 0, 20)));
    }

    private void assertMissingTenantContext(Supplier<?> action)
    {
        RuntimeException failure = assertThrows(RuntimeException.class, action::get);
        assertTrue(failure instanceof IllegalStateException || hasIllegalStateCause(failure));
    }

    private boolean hasIllegalStateCause(Throwable failure)
    {
        Throwable cause = failure.getCause();
        while (cause != null)
        {
            if (cause instanceof IllegalStateException)
            {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private <T> T inTransaction(TestFixtures.CabinetFixture target, UUID actor, Supplier<T> action)
    {
        return asTenant(target, actor, () -> transactions.execute(status -> action.get()));
    }

    private <T> T asTenant(TestFixtures.CabinetFixture target, UUID actor, Supplier<T> action)
    {
        SecurityContext previous = SecurityContextHolder.getContext();
        SecurityContext security = SecurityContextHolder.createEmptyContext();
        var principal = User.withUsername(actor.toString()).password("synthetic-unused")
            .authorities("ACCOUNT").build();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
            principal, null, principal.getAuthorities()));
        SecurityContextHolder.setContext(security);
        try
        {
            return cabinetAccess.execute(target.cabinetId(), action);
        } finally
        {
            SecurityContextHolder.setContext(previous);
        }
    }

    private void ensureMembership(UUID cabinetId, UUID user, String role, String staffType)
    {
        String memberships = tablePlatform("cabinet_memberships");
        Integer count = jdbc.queryForObject("SELECT count(*) FROM " + memberships
            + " WHERE cabinet_id = ? AND user_id = ? AND status = 'ACTIVE' AND revoked_at IS NULL",
            Integer.class, cabinetId, user);
        if (Integer.valueOf(0).equals(count))
        {
            TestFixtures.createMembership(jdbc, PLATFORM.schema(), cabinetId, user, role, staffType);
        }
    }

    private UUID patient(TestFixtures.CabinetFixture target, UUID cabinetId)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(target, "patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional', 'Patient', TIMESTAMPTZ '2025-01-01 00:00:00+00',"
            + " TIMESTAMPTZ '2025-01-01 00:00:00+00')", id, cabinetId, id.toString());
        return id;
    }

    private UUID appointment(TestFixtures.CabinetFixture target, UUID patient, OffsetDateTime startsAt, int duration)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table(target, "appointments")
            + " (id, patient_id, starts_at, ends_at, duration_minutes, status, version, created_at, updated_at,"
            + " created_by, updated_by) VALUES (?, ?, ?, ?, ?, 'SCHEDULED', 1, ?, ?, ?, ?)", id, patient, startsAt,
            startsAt.plusMinutes(duration), duration, startsAt, startsAt, owner, owner);
        return id;
    }

    private String table(TestFixtures.CabinetFixture target, String name)
    {
        return OwnedTestDatabase.identifier(target.schemaName()) + "." + name;
    }

    private String tablePlatform(String name)
    {
        return OwnedTestDatabase.identifier(PLATFORM.schema()) + "." + name;
    }

    @AfterAll
    void removeOnlyOwnedFixtures()
    {
        dataSource.close();
        resources.close();
        PLATFORM.close();
    }
}

package com.docukore.cabinet.appointment;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.cabinet.access.AuthorizedCabinetAccessWithPermissions;
import com.docukore.tenant.TenantContext;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** Real appointment transactions under concurrent commits and forced physical runtime connection reuse. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppointmentTransactionIntegrationTest extends SharedSpringBootTest
{
    /** Independently owned platform and tenant allocation receipts. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("appointment_tx");
    /** Restricted HTTP fixture also owns cleanup of tenant receipts and the runtime pool. */
    private final AppointmentHttpFixture fixture;
    /** Unmodified service used by concurrent writers. */
    private final AppointmentService service;
    /** Real service collaborators retained for constructing an observation-only service. */
    private final CurrentAccount account;
    /** Fresh platform authorization. */
    private final CabinetAuthorizationService authorization;
    /** Real tenant context gateway. */
    private final AuthorizedCabinetAccessWithPermissions access;
    /** Real transactional value-free auditing. */
    private final AuditService audit;
    /** Shared tenant write template. */
    private final TransactionTemplate writes;
    /** Shared tenant read template. */
    private final TransactionTemplate reads;
    /** Production clock. */
    private final Clock clock;
    /** Used only to inspect the already-enlisted connection. */
    private final EntityManagerFactory entityManagers;

    AppointmentTransactionIntegrationTest(@LocalServerPort int port, HikariDataSource dataSource,
        PasswordEncoder passwords, AppointmentService service,
        CurrentAccount account, CabinetAuthorizationService authorization,
        AuthorizedCabinetAccessWithPermissions access, AuditService audit,
        @Qualifier("tenantReadCommittedWriteTransactions") TransactionTemplate writes,
        @Qualifier("tenantReadTransactions") TransactionTemplate reads, Clock clock,
        EntityManagerFactory entityManagers)
    {
        fixture = new AppointmentHttpFixture(PLATFORM, dataSource, passwords, port);
        this.service = service;
        this.account = account;
        this.authorization = authorization;
        this.access = access;
        this.audit = audit;
        this.writes = writes;
        this.reads = reads;
        this.clock = clock;
        this.entityManagers = entityManagers;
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
    void dayCountAndContentUseOneSnapshotAcrossAConcurrentBooking() throws Exception
    {
        UUID owner = fixture.newOwner();
        var cabinet = fixture.newCabinet(owner);
        UUID patient = fixture.insertPatient(cabinet);
        as(owner, () -> service.setTimeZone(new AgendaTimeZoneRequest("UTC")));
        var original = as(owner, () -> service.create(request(patient, "2036-01-02T09:00")));
        var counted = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        var persistence = new AppointmentPersistence(entityManagers);
        var settings = new AgendaSettingsRepository(persistence, account, authorization);
        var observed = spy(new AppointmentRepository(persistence));
        doAnswer(invocation ->
        {
            Object result = invocation.callRealMethod();
            assertIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            counted.countDown();
            assertTrue(committed.await(20, TimeUnit.SECONDS), "Concurrent booking did not commit");
            return result;
        }).when(observed).countDay(any());
        var reader = observedService(settings, observed);
        try (var executor = Executors.newSingleThreadExecutor())
        {
            var page = executor.submit(() -> as(owner, () -> reader.day("2036-01-02", 0, 50)));
            try
            {
                assertTrue(counted.await(20, TimeUnit.SECONDS), "Day count did not reach its barrier");
                as(owner, () -> service.create(request(patient, "2036-01-02T10:00")));
            } finally
            {
                committed.countDown();
            }
            var snapshot = page.get(25, TimeUnit.SECONDS);
            assertEquals(1, snapshot.totalElements());
            assertEquals(1, snapshot.content().size());
            assertEquals(original.id(), snapshot.content().getFirst().id());
        }
        assertEquals(2, as(owner, () -> service.day("2036-01-02", 0, 50)).totalElements());
        assertBaselinePool();
    }

    @Test
    void historyCountAndContentUseOneSnapshotAcrossAConcurrentEdit() throws Exception
    {
        UUID owner = fixture.newOwner();
        var cabinet = fixture.newCabinet(owner);
        UUID patient = fixture.insertPatient(cabinet);
        as(owner, () -> service.setTimeZone(new AgendaTimeZoneRequest("UTC")));
        var original = as(owner, () -> service.create(request(patient, "2036-02-03T09:00")));
        var counted = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        var persistence = new AppointmentPersistence(entityManagers);
        var settings = new AgendaSettingsRepository(persistence, account, authorization);
        var repository = new AppointmentRepository(persistence);
        var observedEvents = spy(new AppointmentEventRepository(persistence));
        doAnswer(invocation ->
        {
            Object result = invocation.callRealMethod();
            assertIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            counted.countDown();
            assertTrue(committed.await(20, TimeUnit.SECONDS), "Concurrent edit did not commit");
            return result;
        }).when(observedEvents).countHistory(original.id());
        var reader = observedService(settings, repository, observedEvents);
        try (var executor = Executors.newSingleThreadExecutor())
        {
            var page = executor.submit(() -> as(owner, () -> reader.history(original.id(), 0, 20)));
            try
            {
                assertTrue(counted.await(20, TimeUnit.SECONDS), "History count did not reach its barrier");
                as(owner, () -> service.update(original.id(),
                    new UpdateAppointmentRequest(Map.of("version", 1, "notes", "Fictional update"))));
            } finally
            {
                committed.countDown();
            }
            var snapshot = page.get(25, TimeUnit.SECONDS);
            assertEquals(1, snapshot.totalElements());
            assertEquals(1, snapshot.content().size());
            assertEquals(1, snapshot.content().getFirst().version());
        }
        assertEquals(2, as(owner, () -> service.history(original.id(), 0, 20)).totalElements());
        assertBaselinePool();
    }

    @Test
    void appointmentSuccessAndSqlFailureReuseOnePhysicalConnectionWithoutTenantStateLeak() throws Exception
    {
        UUID firstOwner = fixture.newOwner();
        UUID secondOwner = fixture.newOwner();
        var first = fixture.newCabinet(firstOwner);
        var second = fixture.newCabinet(secondOwner);
        UUID patientId = UUID.randomUUID();
        fixture.insertPatient(first, patientId);
        fixture.insertPatient(second, patientId);
        as(firstOwner, () -> service.setTimeZone(new AgendaTimeZoneRequest("UTC")));
        as(secondOwner, () -> service.setTimeZone(new AgendaTimeZoneRequest("UTC")));
        var pid = new AtomicInteger();
        var calls = new AtomicInteger();
        var persistence = new AppointmentPersistence(entityManagers);
        var observedSettings = spy(new AgendaSettingsRepository(persistence, account, authorization));
        doAnswer(invocation ->
        {
            invocation.callRealMethod();
            int actual = connectionPid();
            if (pid.get() == 0)
            {
                pid.set(actual);
            }
            assertEquals(pid.get(), actual);
            assertIsolation(Connection.TRANSACTION_READ_COMMITTED);
            assertEquals(calls.getAndIncrement() < 2 ? first.schemaName() : second.schemaName(), tenantSchema());
            return null;
        }).when(observedSettings).requireReady();
        var writer = observedService(observedSettings, new AppointmentRepository(persistence));
        var reserved = new ArrayList<Connection>();
        try
        {
            // Reserve all but one existing runtime slot; no replacement pool or data source is introduced.
            int size = fixture.fixtureDataSource().getMaximumPoolSize();
            for (int index = 1; index < size; index++)
            {
                reserved.add(fixture.fixtureDataSource().getConnection());
            }
            var created = as(firstOwner, () -> writer.create(request(patientId, "2036-03-04T09:00")));
            assertEquals(patientId, created.patient().id());
            assertBaseline(pid.get());
            assertThrows(AppointmentConflict.class,
                () -> as(firstOwner, () -> writer.create(request(patientId, "2036-03-04T09:15"))));
            assertBaseline(pid.get());
            var other = as(secondOwner, () -> writer.create(request(patientId, "2036-03-04T09:00")));
            assertEquals(patientId, other.patient().id());
            assertBaseline(pid.get());
            assertEquals(3, calls.get());
        } finally
        {
            for (Connection connection : reserved)
            {
                connection.close();
            }
        }
        for (var cabinet : java.util.List.of(first, second))
        {
            assertEquals(1L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
                + fixture.tenantTable(cabinet, "appointments"), Long.class));
            assertEquals(1L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
                + fixture.tenantTable(cabinet, "appointment_events"), Long.class));
            assertEquals(1L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
                + fixture.tenantTable(cabinet, "audit_logs")
                + " WHERE entity_type = 'appointment' AND operation = 'CREATE'", Long.class));
        }
    }

    @Test
    void appointmentRollbackOnEventOrAuditFailureLeavesNoPartiallyCommittedAppointmentOrEvent() throws Exception
    {
        UUID owner = fixture.newOwner();
        var cabinet = fixture.newCabinet(owner);
        UUID patient = fixture.insertPatient(cabinet);
        as(owner, () -> service.setTimeZone(new AgendaTimeZoneRequest("UTC")));

        var persistence = new AppointmentPersistence(entityManagers);
        var settings = new AgendaSettingsRepository(persistence, account, authorization);
        var repository = new AppointmentRepository(persistence);
        var failingEvents = spy(new AppointmentEventRepository(persistence));
        doAnswer(invocation ->
        {
            throw new AppointmentUnavailable();
        }).when(failingEvents).insertEvent(any());
        var eventFailingWriter = observedService(settings, repository, failingEvents);

        assertThrows(AppointmentUnavailable.class,
            () -> as(owner, () -> eventFailingWriter.create(request(patient, "2036-04-05T09:00"))));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(cabinet, "appointments"), Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(cabinet, "appointment_events"), Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(cabinet, "audit_logs")
            + " WHERE entity_type = 'appointment'", Long.class));

        var failingAudit = spy(audit);
        doAnswer(invocation ->
        {
            throw new IllegalStateException("synthetic audit failure");
        }).when(failingAudit).recordEvent(any(), any(), any(), any(), any());
        var auditFailingWriter = new AppointmentService(settings, repository,
            new AppointmentEventRepository(persistence), account, authorization, access, failingAudit, writes, reads,
            clock);

        assertThrows(IllegalStateException.class,
            () -> as(owner, () -> auditFailingWriter.create(request(patient, "2036-04-05T09:00"))));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(cabinet, "appointments"), Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(cabinet, "appointment_events"), Long.class));
        assertEquals(0L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(cabinet, "audit_logs")
            + " WHERE entity_type = 'appointment'", Long.class));

        assertThrows(IllegalStateException.class,
            () -> as(owner, () -> auditFailingWriter.setTimeZone(new AgendaTimeZoneRequest("Europe/Paris"))));
        assertEquals("UTC", fixture.jdbc().queryForObject("SELECT time_zone FROM "
            + fixture.tenantTable(cabinet, "agenda_settings"), String.class));
        assertEquals(1L, fixture.jdbc().queryForObject("SELECT count(*) FROM "
            + fixture.tenantTable(cabinet, "audit_logs")
            + " WHERE entity_type = 'cabinet' AND operation = 'UPDATE'", Long.class));
        assertBaselinePool();
    }

    private AppointmentService observedService(AgendaSettingsRepository settings, AppointmentRepository observed)
    {
        return observedService(settings, observed,
            new AppointmentEventRepository(new AppointmentPersistence(entityManagers)));
    }

    private AppointmentService observedService(AgendaSettingsRepository settings, AppointmentRepository observed,
        AppointmentEventRepository observedEvents)
    {
        return new AppointmentService(settings, observed, observedEvents, account, authorization, access, audit,
            writes, reads, clock);
    }

    private CreateAppointmentRequest request(UUID patient, String start)
    {
        return new CreateAppointmentRequest(patient, start, null, 30, null, null);
    }

    private <T> T as(UUID actor, Supplier<T> action)
    {
        var previous = SecurityContextHolder.getContext();
        var security = SecurityContextHolder.createEmptyContext();
        var principal = User.withUsername(actor.toString()).password("synthetic-unused").authorities("ACCOUNT").build();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
            principal, null, principal.getAuthorities()));
        SecurityContextHolder.setContext(security);
        try
        {
            return action.get();
        } finally
        {
            SecurityContextHolder.setContext(previous);
            assertFalse(TenantContext.isPresent());
        }
    }

    private int connectionPid()
    {
        return enlisted().doReturningWork(connection ->
        {
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT pg_catalog.pg_backend_pid()"))
            {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        });
    }

    private String tenantSchema()
    {
        return enlisted().doReturningWork(Connection::getSchema);
    }

    private void assertIsolation(int expected)
    {
        int actual = enlisted().doReturningWork(Connection::getTransactionIsolation);
        assertEquals(expected, actual);
    }

    private Session enlisted()
    {
        var entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagers);
        assertNotNull(entityManager);
        return entityManager.unwrap(Session.class);
    }

    private void assertBaselinePool() throws Exception
    {
        var held = new ArrayList<Connection>();
        try
        {
            for (int index = 0; index < fixture.fixtureDataSource().getMaximumPoolSize(); index++)
            {
                Connection connection = fixture.fixtureDataSource().getConnection();
                held.add(connection);
                assertEquals(PLATFORM.schema(), connection.getSchema());
                assertEquals(Connection.TRANSACTION_READ_COMMITTED, connection.getTransactionIsolation());
                assertTrue(connection.getAutoCommit());
                assertFalse(connection.isReadOnly());
            }
        } finally
        {
            for (Connection connection : held)
            {
                connection.close();
            }
        }
    }

    private void assertBaseline(int pid) throws Exception
    {
        assertFalse(TenantContext.isPresent());
        try (Connection connection = fixture.fixtureDataSource().getConnection();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT pg_catalog.pg_backend_pid(), current_schema()"))
        {
            assertTrue(rows.next());
            assertEquals(pid, rows.getInt(1));
            assertEquals(PLATFORM.schema(), rows.getString(2));
            assertEquals(PLATFORM.schema(), connection.getSchema());
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, connection.getTransactionIsolation());
            assertTrue(connection.getAutoCommit());
            assertFalse(connection.isReadOnly());
        }
    }
}

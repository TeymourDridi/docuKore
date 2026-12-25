package com.docukore.cabinet.appointment;

import com.docukore.cabinet.access.AuthorizedCabinetAccess;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.support.TestSchemaAllocator;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real PostgreSQL tenant-transaction coverage for AgendaSettingsRepository readiness and timezone persistence. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AgendaSettingsRepositoryIntegrationTest extends SharedSpringBootTest
{
    /** Fully migrated invocation-owned platform shared by this class only. */
    private static final TestFixtures.OwnedPlatform PLATFORM =
        TestFixtures.createPlatform("agenda_settings_platform");
    /** Runtime pool closed before invocation-owned namespaces are removed. */
    private final HikariDataSource dataSource;
    /** Production agenda settings repository under test. */
    private final AgendaSettingsRepository settings;
    /** Existing association gateway that establishes the trusted tenant context. */
    private final AuthorizedCabinetAccess cabinetAccess;
    /** Actual tenant READ_COMMITTED transaction template. */
    private final TransactionTemplate transactions;
    /** Repeatable-read snapshot transaction template for isolation rejection checks. */
    private final TransactionTemplate repeatableReadTransactions;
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

    AgendaSettingsRepositoryIntegrationTest(HikariDataSource dataSource, AgendaSettingsRepository settings,
        AuthorizedCabinetAccess cabinetAccess, @Qualifier("transactionManager") PlatformTransactionManager manager)
    {
        this.dataSource = dataSource;
        this.settings = settings;
        this.cabinetAccess = cabinetAccess;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.repeatableReadTransactions = new TransactionTemplate(manager);
        this.repeatableReadTransactions.setReadOnly(true);
        this.repeatableReadTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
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
        ensureMembership(owner, "OWNER", "DOCTOR");
        ensureMembership(member, "MEMBER", "SECRETARY");
    }

    @Test
    void repositoryRejectsMissingTrustedTenantMissingJoinedTransactionAndRepeatableReadOnWriteLocks()
    {
        assertMissingTenantContext(() ->
        {
            settings.requireReady();
            return null;
        });
        assertMissingTenantContext(settings::timeZone);
        assertMissingTenantContext(() -> asTenant(owner, () ->
        {
            settings.requireReady();
            return null;
        }));

        assertNull(inRepeatableRead(owner, settings::timeZone));
        assertRepeatableReadRejected(() -> inRepeatableRead(owner, settings::lockTimeZone));
        assertRepeatableReadRejected(() -> inRepeatableRead(owner, settings::lockConfiguredTimeZone));
        assertRepeatableReadRejected(() -> inRepeatableRead(owner, () -> settings.setTimeZone("UTC")));
        assertNull(inTransaction(owner, settings::timeZone));
        assertNull(jdbc.queryForObject("SELECT initialized_by FROM " + table("agenda_settings"), UUID.class));
        assertNull(jdbc.queryForObject("SELECT initialized_at FROM " + table("agenda_settings"),
            OffsetDateTime.class));
    }

    @Test
    void finalReadinessPassesAndIncompleteTenantFailsClosed()
    {
        assertEquals("12", jdbc.queryForObject("SELECT version FROM " + table("flyway_schema_history_tenant")
            + " WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1", String.class));
        inTransaction(owner, () ->
        {
            settings.requireReady();
            return null;
        });

        UUID incompleteOwner = TestFixtures.createUser(jdbc, PLATFORM.schema());
        cabinet = TestSchemaAllocator.allocateSchema(jdbc, PLATFORM.schema(), resources, incompleteOwner, "7")
            .toCabinetFixture(incompleteOwner);
        ensureMembership(incompleteOwner, "OWNER", "DOCTOR");
        assertEquals("7", jdbc.queryForObject("SELECT version FROM " + table("flyway_schema_history_tenant")
            + " WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1", String.class));
        assertThrows(AppointmentUnavailable.class, () -> inTransaction(incompleteOwner, () ->
        {
            settings.requireReady();
            return null;
        }));
    }

    @Test
    void ownerCanCorrectTimezoneBeforeBookingPreservingOriginalProvenanceAndSameZoneIsANoOp()
    {
        UUID coOwner = TestFixtures.createUser(jdbc, PLATFORM.schema());
        ensureMembership(coOwner, "OWNER", "DOCTOR");
        assertNull(inTransaction(owner, settings::timeZone));
        assertNull(inTransaction(owner, settings::lockTimeZone));
        assertThrows(AppointmentSetupRequired.class,
            () -> inTransaction(owner, settings::lockConfiguredTimeZone));
        assertThrows(AccessDeniedException.class, () -> inTransaction(member, () ->
            settings.setTimeZone("Africa/Tunis")));

        var initial = inTransaction(owner, () -> settings.setTimeZone("Africa/Tunis"));
        assertNull(initial.previous());
        assertEquals("Africa/Tunis", initial.selected());
        assertTrue(initial.changed());

        UUID initializedBy = jdbc.queryForObject("SELECT initialized_by FROM " + table("agenda_settings"),
            UUID.class);
        OffsetDateTime initializedAt = jdbc.queryForObject("SELECT initialized_at FROM " + table("agenda_settings"),
            OffsetDateTime.class);
        assertEquals(owner, initializedBy);
        assertEquals("Africa/Tunis", inTransaction(owner, settings::lockConfiguredTimeZone));

        var corrected = inTransaction(coOwner, () -> settings.setTimeZone("Europe/Paris"));
        assertEquals("Africa/Tunis", corrected.previous());
        assertEquals("Europe/Paris", corrected.selected());
        assertTrue(corrected.changed());
        assertEquals("Europe/Paris", inTransaction(owner, settings::lockConfiguredTimeZone));
        assertEquals(initializedBy, jdbc.queryForObject("SELECT initialized_by FROM " + table("agenda_settings"),
            UUID.class));
        assertEquals(initializedAt, jdbc.queryForObject("SELECT initialized_at FROM " + table("agenda_settings"),
            OffsetDateTime.class));

        var unchanged = inTransaction(owner, () -> settings.setTimeZone("Europe/Paris"));
        assertEquals("Europe/Paris", unchanged.previous());
        assertEquals("Europe/Paris", unchanged.selected());
        assertFalse(unchanged.changed());
        assertEquals(initializedBy, jdbc.queryForObject("SELECT initialized_by FROM " + table("agenda_settings"),
            UUID.class));
        assertEquals(initializedAt, jdbc.queryForObject("SELECT initialized_at FROM " + table("agenda_settings"),
            OffsetDateTime.class));
    }

    @Test
    void timezoneCorrectionIsLockedAfterAnyPersistedAppointmentIncludingCancelledHistory()
    {
        assertEquals("Africa/Tunis", inTransaction(owner, () -> settings.setTimeZone("Africa/Tunis")).selected());
        UUID patient = patient();
        appointment(patient, OffsetDateTime.parse("2025-01-02T10:00:00Z"), 30, "CANCELLED");
        assertThrows(AppointmentTimeZoneLocked.class, () -> inTransaction(owner, () ->
            settings.setTimeZone("UTC")));
        var unchanged = inTransaction(owner, () -> settings.setTimeZone("Africa/Tunis"));
        assertEquals("Africa/Tunis", unchanged.selected());
        assertFalse(unchanged.changed());
        assertEquals("Africa/Tunis", inTransaction(owner, settings::lockConfiguredTimeZone));
    }

    private void assertMissingTenantContext(Supplier<?> action)
    {
        RuntimeException failure = assertThrows(RuntimeException.class, action::get);
        assertTrue(failure instanceof IllegalStateException || hasIllegalStateCause(failure));
    }

    private void assertRepeatableReadRejected(Supplier<?> action)
    {
        InvalidDataAccessApiUsageException failure = assertThrows(
            InvalidDataAccessApiUsageException.class, action::get);
        IllegalStateException cause = assertInstanceOf(IllegalStateException.class, failure.getCause());
        assertEquals("Agenda writes require read-committed isolation", cause.getMessage());
        assertTrue(failure.getMessage().contains("Agenda writes require read-committed isolation"));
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

    private <T> T inTransaction(UUID actor, Supplier<T> action)
    {
        return asTenant(actor, () -> transactions.execute(status -> action.get()));
    }

    private <T> T inRepeatableRead(UUID actor, Supplier<T> action)
    {
        return asTenant(actor, () -> repeatableReadTransactions.execute(status -> action.get()));
    }

    private <T> T asTenant(UUID actor, Supplier<T> action)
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
            return cabinetAccess.execute(cabinet.cabinetId(), action);
        } finally
        {
            SecurityContextHolder.setContext(previous);
        }
    }

    private void ensureMembership(UUID user, String role, String staffType)
    {
        String memberships = tablePlatform("cabinet_memberships");
        Integer count = jdbc.queryForObject("SELECT count(*) FROM " + memberships
            + " WHERE cabinet_id = ? AND user_id = ? AND status = 'ACTIVE' AND revoked_at IS NULL",
            Integer.class, cabinet.cabinetId(), user);
        if (Integer.valueOf(0).equals(count))
        {
            TestFixtures.createMembership(jdbc, PLATFORM.schema(), cabinet.cabinetId(), user, role, staffType);
        }
    }

    private UUID patient()
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table("patients")
            + " (id, cabinet_id, patient_number, legal_given_name, legal_family_name, created_at, updated_at)"
            + " VALUES (?, ?, ?, 'Fictional', 'Patient', TIMESTAMPTZ '2025-01-01 00:00:00+00',"
            + " TIMESTAMPTZ '2025-01-01 00:00:00+00')", id, cabinet.cabinetId(), id.toString());
        return id;
    }

    private UUID appointment(UUID patient, OffsetDateTime startsAt, int duration, String status)
    {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table("appointments")
            + " (id, patient_id, starts_at, ends_at, duration_minutes, status, version, created_at, updated_at,"
            + " created_by, updated_by) VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?)", id, patient, startsAt,
            startsAt.plusMinutes(duration), duration, status, startsAt, startsAt, owner, owner);
        return id;
    }

    private String table(String name)
    {
        return OwnedTestDatabase.identifier(cabinet.schemaName()) + "." + name;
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

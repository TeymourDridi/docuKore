package com.docukore.cabinet.appointment;

import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.support.TestSchemaAllocator;
import com.docukore.cabinet.access.AuthorizedCabinetAccess;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Qualifier;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real tenant-transaction coverage for appointment readiness, agenda setup and read primitives. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppointmentRepositoryIntegrationTest extends SharedSpringBootTest
{
    /** Fully migrated invocation-owned platform shared by this class only. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("appointment_platform");
    /** Runtime pool closed before invocation-owned namespaces are removed. */
    private final HikariDataSource dataSource;
    /** Production repository under test. */
    private final AppointmentRepository repository;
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

    AppointmentRepositoryIntegrationTest(HikariDataSource dataSource, AppointmentRepository repository,
        AuthorizedCabinetAccess cabinetAccess, @Qualifier("transactionManager") PlatformTransactionManager manager)
    {
        this.dataSource = dataSource;
        this.repository = repository;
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
        ensureMembership(owner, "OWNER", "DOCTOR");
        ensureMembership(member, "MEMBER", "SECRETARY");
    }

    @Test
    void pendingPatientErasureRejectsAppointmentAdmissionUntilCompleted()
    {
        UUID patient = patient();
        UUID operation = UUID.randomUUID();
        jdbc.update("INSERT INTO " + table("patient_document_deletions")
            + " (id, target_kind, patient_id, accepted_by, impact_fingerprint)"
            + " VALUES (?, 'PATIENT', ?, ?, decode('00', 'hex'))", operation, patient, owner);
        assertThrows(AppointmentRepository.Conflict.class,
            () -> inTransaction(owner, () -> repository.lockPatient(patient)));
        jdbc.update("UPDATE " + table("patient_document_deletions")
            + " SET state = 'COMPLETED', completed_at = now() WHERE id = ?", operation);
        assertFalse(inTransaction(owner, () -> repository.lockPatient(patient)));
    }

    @Test
    void repositoryRejectsMissingTrustedTenantAndMissingJoinedTenantTransaction()
    {
        assertMissingTenantContext(() ->
        {
            repository.requireReady();
            return null;
        });
        assertMissingTenantContext(() -> repository.timeZone());
        assertMissingTenantContext(() -> asTenant(owner, () ->
        {
            repository.requireReady();
            return null;
        }));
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

    @Test
    void finalReadinessPassesAndIncompleteTenantFailsClosed()
    {
        assertEquals("12", jdbc.queryForObject("SELECT version FROM " + table("flyway_schema_history_tenant")
            + " WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1", String.class));
        inTransaction(owner, () ->
        {
            repository.requireReady();
            return null;
        });

        UUID incompleteOwner = TestFixtures.createUser(jdbc, PLATFORM.schema());
        cabinet = TestSchemaAllocator.allocateSchema(jdbc, PLATFORM.schema(), resources, incompleteOwner, "7")
            .toCabinetFixture(incompleteOwner);
        ensureMembership(incompleteOwner, "OWNER", "DOCTOR");
        assertEquals("7", jdbc.queryForObject("SELECT version FROM " + table("flyway_schema_history_tenant")
            + " WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1", String.class));
        assertThrows(AppointmentRepository.Unavailable.class, () -> inTransaction(incompleteOwner, () ->
        {
            repository.requireReady();
            return null;
        }));
    }

    @Test
    void ownerCanCorrectTimezoneBeforeBookingPreservingOriginalProvenanceAndSameZoneIsANoOp()
    {
        UUID coOwner = TestFixtures.createUser(jdbc, PLATFORM.schema());
        ensureMembership(coOwner, "OWNER", "DOCTOR");
        assertNull(inTransaction(owner, repository::timeZone));
        assertThrows(AccessDeniedException.class, () -> inTransaction(member, () ->
            repository.setTimeZone("Africa/Tunis")));

        assertEquals("Africa/Tunis", inTransaction(owner, () -> repository.setTimeZone("Africa/Tunis")));
        UUID initializedBy = jdbc.queryForObject("SELECT initialized_by FROM " + table("agenda_settings"),
            UUID.class);
        OffsetDateTime initializedAt = jdbc.queryForObject("SELECT initialized_at FROM " + table("agenda_settings"),
            OffsetDateTime.class);
        assertEquals(owner, initializedBy);
        assertEquals("Africa/Tunis", inTransaction(owner, repository::lockConfiguredTimeZone));
        assertEquals("Europe/Paris", inTransaction(coOwner, () -> repository.setTimeZone("Europe/Paris")));
        assertEquals("Europe/Paris", inTransaction(owner, repository::lockConfiguredTimeZone));
        assertEquals(initializedBy, jdbc.queryForObject("SELECT initialized_by FROM " + table("agenda_settings"),
            UUID.class));
        assertEquals(initializedAt, jdbc.queryForObject("SELECT initialized_at FROM " + table("agenda_settings"),
            OffsetDateTime.class));
        assertEquals("Europe/Paris", inTransaction(owner, () -> repository.setTimeZone("Europe/Paris")));
        assertEquals(initializedBy, jdbc.queryForObject("SELECT initialized_by FROM " + table("agenda_settings"),
            UUID.class));
        assertEquals(initializedAt, jdbc.queryForObject("SELECT initialized_at FROM " + table("agenda_settings"),
            OffsetDateTime.class));
    }

    @Test
    void timezoneCorrectionIsLockedAfterAnyPersistedAppointmentIncludingCancelledHistory()
    {
        assertEquals("Africa/Tunis", inTransaction(owner, () -> repository.setTimeZone("Africa/Tunis")));
        UUID patient = patient();
        appointment(patient, OffsetDateTime.parse("2025-01-02T10:00:00Z"), 30, "CANCELLED");
        assertThrows(AppointmentRepository.TimeZoneLocked.class, () -> inTransaction(owner, () ->
            repository.setTimeZone("UTC")));
        assertEquals("Africa/Tunis", inTransaction(owner, () -> repository.setTimeZone("Africa/Tunis")));
        assertEquals("Africa/Tunis", inTransaction(owner, repository::lockConfiguredTimeZone));
    }

    @Test
    void lockConfiguredTimezoneRequiresSetupAndLockPatientReturnsArchiveStateOrSafeNotFound()
    {
        assertThrows(AppointmentRepository.SetupRequired.class,
            () -> inTransaction(owner, repository::lockConfiguredTimeZone));
        assertEquals("UTC", inTransaction(owner, () -> repository.setTimeZone("UTC")));

        UUID active = patient();
        UUID archived = patient();
        jdbc.update("UPDATE " + table("patients") + " SET archived_at = ? WHERE id = ?",
            OffsetDateTime.parse("2025-01-01T00:00:00Z"), archived);
        assertFalse(inTransaction(owner, () -> repository.lockPatient(active)));
        assertTrue(inTransaction(owner, () -> repository.lockPatient(archived)));
        assertThrows(AppointmentRepository.PatientNotFound.class,
            () -> inTransaction(owner, () -> repository.lockPatient(UUID.randomUUID())));
    }

    @Test
    void findDayIdsUsesHalfOpenBoundariesOrdersAndPaginatesWithoutCrossMidnightFalsePositives()
    {
        AgendaTime.DayBoundaries day = AgendaTime.dayBoundaries("2025-01-02", "UTC");
        UUID patient = patient();
        UUID endedAtStart = appointment(patient, OffsetDateTime.parse("2025-01-01T23:30:00Z"), 30, "CANCELLED");
        UUID crossing = appointment(patient, OffsetDateTime.parse("2025-01-01T23:55:00Z"), 10, "CANCELLED");
        UUID inside = appointment(patient, OffsetDateTime.parse("2025-01-02T10:00:00Z"), 30, "CANCELLED");
        UUID startsAtEnd = appointment(patient, OffsetDateTime.parse("2025-01-03T00:00:00Z"), 30, "CANCELLED");
        assertEquals(List.of(crossing, inside), inTransaction(owner, () -> repository.findDayIds(day, 0, 100)));
        assertEquals(List.of(crossing), inTransaction(owner, () -> repository.findDayIds(day, 0, 1)));
        assertEquals(List.of(inside), inTransaction(owner, () -> repository.findDayIds(day, 1, 1)));
        assertFalse(inTransaction(owner, () -> repository.findDayIds(day, 2, 1)).contains(endedAtStart));
        assertFalse(inTransaction(owner, () -> repository.findDayIds(day, 0, 100)).contains(startsAtEnd));

        AgendaTime.DayBoundaries skipped = AgendaTime.dayBoundaries("2011-12-30", "Pacific/Apia");
        assertTrue(skipped.isEmpty());
        appointment(patient, OffsetDateTime.parse("2011-12-30T09:55:00Z"), 10, "CANCELLED");
        assertEquals(List.of(), inTransaction(owner, () -> repository.findDayIds(skipped, 0, 100)));
    }

    private <T> T inTransaction(UUID actor, Supplier<T> action)
    {
        return asTenant(actor, () -> transactions.execute(status -> action.get()));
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

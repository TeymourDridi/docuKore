package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.platform.cabinet.CabinetRegistrationRepository;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct PostgreSQL integration tests for {@link CabinetProvisioningLedger} and concurrent
 * {@link CabinetProvisioningService#provision(UUID, UUID)} behavior, runtime grant verification
 * failure, independent failure recording, and finalizer lock fencing without reflection.
 */
class CabinetProvisioningLedgerIntegrationTest
{
    /** Fixed clock verifying deterministic 720-hour HOSTED trial timestamps. */
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-24T10:00:00Z");
    /** Isolated migrated platform owned by this test class. */
    private static TestFixtures.OwnedPlatform ownedPlatform;
    /** Platform JDBC template. */
    private static JdbcTemplate jdbc;
    /** Isolated platform schema name. */
    private static String platform;
    /** Quoted platform schema identifier. */
    private static String quotedPlatform;
    /** Ambient Spring transaction template for rollback independence assertions. */
    private static TransactionTemplate transactions;
    /** Permanent allocation repository. */
    private static CabinetRegistrationRepository repository;
    /** Provisioning properties targeting the real test database. */
    private static CabinetProvisioningProperties properties;
    /** Lock session collaborator. */
    private static ProvisioningLockSession lockSession;
    /** Schema provisioner collaborator. */
    private static CabinetSchemaProvisioner schemaProvisioner;
    /** Ledger under test in HOSTED mode. */
    private static CabinetProvisioningLedger hostedLedger;
    /** Full provisioning service in HOSTED mode. */
    private static CabinetProvisioningService hostedService;

    @BeforeAll
    static void openPlatform()
    {
        ownedPlatform = TestFixtures.createPlatform("ledger_prov_platform");
        jdbc = ownedPlatform.jdbc();
        platform = ownedPlatform.schema();
        quotedPlatform = OwnedTestDatabase.identifier(platform);
        initializeFreshSequence();
        var manager = new DataSourceTransactionManager(ownedPlatform.migratorDataSource());
        transactions = new TransactionTemplate(manager);
        var allocation = new TransactionTemplate(manager);
        allocation.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        PlatformProperties platformProps = new PlatformProperties(platform);
        repository = new CabinetRegistrationRepository(jdbc, allocation, platformProps);
        properties = new CabinetProvisioningProperties(
            OwnedTestDatabase.jdbcUrl(), OwnedTestDatabase.username(), OwnedTestDatabase.password(),
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(45));
        lockSession = new ProvisioningLockSession(properties, platformProps);
        schemaProvisioner = new CabinetSchemaProvisioner(properties, platformProps);
        hostedLedger = new CabinetProvisioningLedger(
            jdbc, platformProps, new DeploymentProperties(DeploymentProperties.Mode.HOSTED),
            lockSession, schemaProvisioner, Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC));
        hostedService = new CabinetProvisioningService(
            repository, properties, lockSession, schemaProvisioner, hostedLedger);
    }

    @AfterAll
    static void closeMigratorPoolOnly()
    {
        if (ownedPlatform != null)
        {
            ownedPlatform.migratorDataSource().close();
            ownedPlatform = null;
        }
    }

    @Test
    void matchingFailureCommitsIndependentlyOfAmbientSpringTransaction() throws Exception
    {
        Fixture fixture = new Fixture("local");
        UUID attempt = UUID.randomUUID();
        fixture.setState("PROVISIONING", attempt, null, "SUSPENDED");
        transactions.executeWithoutResult(status ->
        {
            try
            {
                hostedLedger.recordFailure(fixture.allocation.cabinetId(), attempt, "PROVISIONING_DATABASE_ERROR");
            } catch (SQLException failure)
            {
                throw new AssertionError(failure);
            }
            assertEquals(new CabinetState("PROVISIONING_FAILED", attempt, "PROVISIONING_DATABASE_ERROR", "SUSPENDED"),
                fixture.state());
            status.setRollbackOnly();
        });
        assertEquals(new CabinetState("PROVISIONING_FAILED", attempt, "PROVISIONING_DATABASE_ERROR", "SUSPENDED"),
            fixture.state());
        assertEquals(0, fixture.count("cabinet_memberships"));
        assertEquals(0, fixture.count("cabinet_subscriptions"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "ACTIVE", "PROVISIONING_FAILED"})
    void matchingAttemptCannotRecordFailureOutsideProvisioningStatus(String status) throws Exception
    {
        Fixture fixture = new Fixture("local");
        UUID attempt = UUID.randomUUID();
        fixture.setState(status, attempt, "EXISTING_EVIDENCE", "SUSPENDED");
        CabinetState before = fixture.state();
        hostedLedger.recordFailure(fixture.allocation.cabinetId(), attempt, "PROVISIONING_DATABASE_ERROR");
        assertEquals(before, fixture.state());
    }

    @Test
    void staleOlderFailureCannotOverwriteNewerAttempt() throws Exception
    {
        Fixture fixture = new Fixture("local");
        UUID older = UUID.randomUUID();
        UUID newer = UUID.randomUUID();
        assertNotEquals(older, newer);
        fixture.setState("PROVISIONING", newer, "NEWER_ATTEMPT_EVIDENCE", "SUSPENDED");
        CabinetState before = fixture.state();
        hostedLedger.recordFailure(fixture.allocation.cabinetId(), older, "PROVISIONING_DATABASE_ERROR");
        assertEquals(before, fixture.state());
    }

    @Test
    void finalizerWithCurrentTokenButNoPhysicalLockCannotCreateCompletionRows() throws Exception
    {
        Fixture fixture = new Fixture("hosted");
        UUID attempt = UUID.randomUUID();
        fixture.setState("PROVISIONING", attempt, null, "SUSPENDED");
        try (Connection conn = lockSession.openConnection())
        {
            conn.setAutoCommit(false);
            schemaProvisioner.createSchemaWithReceipt(
                conn, fixture.allocation.cabinetId(), fixture.allocation.schemaName(),
                fixture.allocation.reservationId());
            conn.commit();
        }
        schemaProvisioner.applyTenantMigrations(fixture.allocation.schemaName());

        CabinetState before = fixture.state();
        try (Connection unlocked = lockSession.openConnection())
        {
            unlocked.setAutoCommit(false);
            try
            {
                CabinetProvisioningException failure = assertThrows(CabinetProvisioningException.class,
                    () -> hostedLedger.finalizeCabinet(unlocked, fixture.allocation.cabinetId(), fixture.accountId,
                        fixture.allocation.schemaName(), fixture.allocation.reservationId(), attempt));
                assertEquals("PROVISIONING_LOCK_LOST", failure.code());
            } finally
            {
                unlocked.rollback();
            }
        }
        assertEquals(before, fixture.state());
        assertEquals(0, fixture.count("cabinet_memberships"));
        assertEquals(0, fixture.count("cabinet_subscriptions"));
    }

    @Test
    void runtimePrivilegeVerificationFailureRollsBackAndRecordsFailureWithoutActivation() throws Exception
    {
        Fixture fixture = new Fixture("hosted");
        try (Connection conn = lockSession.openConnection())
        {
            conn.setAutoCommit(false);
            schemaProvisioner.createSchemaWithReceipt(
                conn, fixture.allocation.cabinetId(), fixture.allocation.schemaName(),
                fixture.allocation.reservationId());
            conn.commit();
        }
        schemaProvisioner.applyTenantMigrations(fixture.allocation.schemaName());

        // Revoke runtime USAGE on this test-owned tenant schema only (no global role changes).
        String quotedTenant = OwnedTestDatabase.identifier(fixture.allocation.schemaName());
        jdbc.execute("REVOKE USAGE ON SCHEMA " + quotedTenant + " FROM docukore_app");

        CabinetProvisioningException failure = assertThrows(CabinetProvisioningException.class,
            () -> hostedService.provision(fixture.registrationId, fixture.accountId));
        assertEquals("PROVISIONING_DATABASE_ERROR", failure.code());
        assertEquals("PROVISIONING_FAILED", fixture.state().status());
        assertEquals("PROVISIONING_DATABASE_ERROR", fixture.state().error());
        assertEquals(0, fixture.count("cabinet_memberships"));
        assertEquals(0, fixture.count("cabinet_subscriptions"));

        // Restore USAGE on the test-owned schema and confirm retry activates cleanly.
        jdbc.execute("GRANT USAGE ON SCHEMA " + quotedTenant + " TO docukore_app");
        ProvisioningResult recovered = hostedService.provision(fixture.registrationId, fixture.accountId);
        assertEquals(new ProvisioningResult(fixture.allocation.cabinetId(), ProvisioningStatus.ACTIVE), recovered);
        assertEquals("ACTIVE", fixture.state().status());
        assertEquals(1, fixture.count("cabinet_memberships"));
        assertEquals(1, fixture.count("cabinet_subscriptions"));
    }

    @Test
    void twoConcurrentProvisionCallsProduceConsistentResultsAndSingleCompletionRows() throws Exception
    {
        UUID accountId = UUID.randomUUID();
        UUID registrationId = seedRegistration(accountId, "hosted");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newFixedThreadPool(2))
        {
            Future<ProvisioningResult> first = pool.submit(() ->
            {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return hostedService.provision(registrationId, accountId);
            });
            Future<ProvisioningResult> second = pool.submit(() ->
            {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return hostedService.provision(registrationId, accountId);
            });

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            ProvisioningResult r1 = first.get(60, TimeUnit.SECONDS);
            ProvisioningResult r2 = second.get(60, TimeUnit.SECONDS);

            assertEquals(r1.cabinetId(), r2.cabinetId());
            List<ProvisioningStatus> statuses = List.of(r1.status(), r2.status());
            assertTrue(statuses.contains(ProvisioningStatus.ACTIVE),
                "At least one concurrent caller must complete provisioning");
            assertTrue(statuses.stream().allMatch(s -> s == ProvisioningStatus.ACTIVE
                || s == ProvisioningStatus.IN_PROGRESS));

            UUID cabinetId = r1.cabinetId();
            assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT provisioning_status FROM " + quotedPlatform + ".cabinets WHERE id = ?",
                String.class, cabinetId));
            assertEquals("READY", jdbc.queryForObject(
                "SELECT migration_status FROM " + quotedPlatform + ".cabinets WHERE id = ?",
                String.class, cabinetId));
            assertEquals(TenantFlyway.LATEST_VERSION, jdbc.queryForObject(
                "SELECT migration_version FROM " + quotedPlatform + ".cabinets WHERE id = ?",
                String.class, cabinetId));
            assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM " + quotedPlatform + ".cabinet_schema_allocations WHERE cabinet_id = ?",
                Integer.class, cabinetId));
            assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM " + quotedPlatform + ".cabinet_memberships WHERE cabinet_id = ?",
                Integer.class, cabinetId));
            assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM " + quotedPlatform + ".cabinet_subscriptions WHERE cabinet_id = ?",
                Integer.class, cabinetId));
            assertEquals(FIXED_INSTANT, jdbc.queryForObject(
                "SELECT trial_started_at FROM " + quotedPlatform + ".cabinet_subscriptions WHERE cabinet_id = ?",
                java.sql.Timestamp.class, cabinetId).toInstant());
        }
    }

    private UUID seedRegistration(UUID accountId, String deploymentMode)
    {
        UUID registrationId = UUID.randomUUID();
        String username = "ledger_" + accountId.toString().replace("-", "");
        String email = "hosted".equals(deploymentMode) ? username + "@example.invalid" : null;
        jdbc.update("INSERT INTO " + quotedPlatform + ".users "
            + "(id, username, username_normalized, email, email_normalized, password_hash, full_name,"
            + " deployment_mode, created_at, activated_at, account_status, email_verified_at)"
            + " VALUES (?, ?, ?, ?, ?, 'fictional-not-a-login-hash', 'Fictional Doctor', ?,"
            + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'ACTIVE', CURRENT_TIMESTAMP)",
            accountId, username, username, email, email, deploymentMode);
        jdbc.update("INSERT INTO " + quotedPlatform
            + ".initial_cabinet_registrations (id, account_id, idempotency_key, cabinet_name) VALUES (?, ?, ?, ?)",
            registrationId, accountId, UUID.randomUUID(), "Fictional Ledger Cabinet " + registrationId);
        return registrationId;
    }

    private static void initializeFreshSequence()
    {
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + quotedPlatform
            + ".cabinet_schema_allocations", Integer.class));
        assertFalse(Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_called FROM " + quotedPlatform
            + ".cabinet_schema_number_seq", Boolean.class)));
        long first;
        do
        {
            first = ThreadLocalRandom.current().nextLong(1_000_000_000_000L, 8_000_000_000_000L);
        } while (jdbc.queryForObject("SELECT count(*) FROM pg_catalog.pg_namespace WHERE nspname IN "
            + "(SELECT 'cabinet' || number::text FROM generate_series(?, ?) AS number)",
            Integer.class, first, first + 1_000) != 0);
        jdbc.queryForObject("SELECT pg_catalog.setval(CAST(? AS pg_catalog.regclass), ?, false)", Long.class,
            quotedPlatform + ".cabinet_schema_number_seq", first);
        assertTrue(first >= 1_000_000_000_000L);
    }

    /**
     * Snapshot of externally visible cabinet provisioning state.
     *
     * @param status               current provisioning status
     * @param attempt              recorded provisioning attempt UUID
     * @param error                sanitized last provisioning error
     * @param administrativeStatus independent administrative availability
     */
    private record CabinetState(String status, UUID attempt, String error, String administrativeStatus)
    {
    }

    /** Seeded registration and permanent allocation fixture. */
    private final class Fixture
    {
        /** Owning account UUID. */
        private final UUID accountId = UUID.randomUUID();
        /** Original registration UUID. */
        private final UUID registrationId;
        /** Permanent sequential allocation. */
        private final CabinetRegistrationRepository.Allocation allocation;

        private Fixture(String deploymentMode)
        {
            this.registrationId = seedRegistration(accountId, deploymentMode);
            this.allocation = repository.allocate(registrationId);
        }

        private void setState(String status, UUID attempt, String error, String administrativeStatus)
        {
            assertEquals(1, jdbc.update("UPDATE " + quotedPlatform
                + ".cabinets SET provisioning_status = ?, provisioning_attempt_id = ?, last_provisioning_error = ?,"
                + " administrative_status = ? WHERE id = ?",
                status, attempt, error, administrativeStatus, allocation.cabinetId()));
        }

        private CabinetState state()
        {
            return jdbc.queryForObject("SELECT provisioning_status, provisioning_attempt_id, "
                + "last_provisioning_error, administrative_status FROM " + quotedPlatform + ".cabinets WHERE id = ?",
                (rs, rowNum) -> new CabinetState(rs.getString(1), rs.getObject(2, UUID.class),
                    rs.getString(3), rs.getString(4)), allocation.cabinetId());
        }

        private int count(String table)
        {
            return jdbc.queryForObject(
                "SELECT count(*) FROM " + quotedPlatform + "." + table + " WHERE cabinet_id = ?",
                Integer.class, allocation.cabinetId());
        }
    }
}

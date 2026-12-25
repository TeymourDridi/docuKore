package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.platform.cabinet.CabinetRegistrationRepository;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.MockedStatic;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies LOCAL vs HOSTED provisioning and ACTIVE replay, missing-registration handling,
 * and privileged connection timeout and cleanup semantics.
 */
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("java.sql.DriverManager")
class LocalTrialSkipTest
{
    /** Isolated migrated platform owned by this test class. */
    private static TestFixtures.OwnedPlatform ownedPlatform;
    /** Platform JDBC template on the isolated test schema. */
    private static JdbcTemplate jdbc;
    /** Real permanent allocation repository. */
    private static CabinetRegistrationRepository repository;
    /** Isolated platform schema name. */
    private static String platform;
    /** Quoted platform schema identifier. */
    private static String quotedPlatform;
    /** Provisioning properties targeting the real test database. */
    private static CabinetProvisioningProperties realProperties;

    @BeforeAll
    static void openPlatform()
    {
        ownedPlatform = TestFixtures.createPlatform("local_trial_platform");
        jdbc = ownedPlatform.jdbc();
        platform = ownedPlatform.schema();
        quotedPlatform = OwnedTestDatabase.identifier(platform);
        initializeFreshSequence();
        var manager = new DataSourceTransactionManager(ownedPlatform.migratorDataSource());
        var allocation = new TransactionTemplate(manager);
        allocation.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        repository = new CabinetRegistrationRepository(jdbc, allocation, new PlatformProperties(platform));
        realProperties = new CabinetProvisioningProperties(
            OwnedTestDatabase.jdbcUrl(), OwnedTestDatabase.username(), OwnedTestDatabase.password(),
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(45));
    }

    @AfterAll
    static void closeMigratorPoolOnly()
    {
        // Do not call ownedPlatform.close() because physical provisioned tenant schemas are immutable receipts.
        if (ownedPlatform != null)
        {
            ownedPlatform.migratorDataSource().close();
            ownedPlatform = null;
        }
    }

    @Test
    void localProvisioningAndActiveReplaySucceedWithoutTrialSubscription()
    {
        CabinetProvisioningService localService = CabinetProvisioningService.create(
            repository, realProperties, jdbc, new PlatformProperties(platform),
            new DeploymentProperties(DeploymentProperties.Mode.LOCAL));

        UUID accountId = UUID.randomUUID();
        UUID registrationId = seedRegistration(accountId, "local");

        ProvisioningResult initial = localService.provision(registrationId, accountId);
        assertEquals(ProvisioningStatus.ACTIVE, initial.status());
        assertEquals(1, count("cabinet_memberships", initial.cabinetId()));
        assertEquals(0, count("cabinet_subscriptions", initial.cabinetId()));

        ProvisioningResult replayed = localService.provision(registrationId, accountId);
        assertEquals(initial, replayed);
        assertEquals(1, count("cabinet_memberships", initial.cabinetId()));
        assertEquals(0, count("cabinet_subscriptions", initial.cabinetId()));
    }

    @Test
    void hostedProvisioningCreatesTrialAndActiveReplayRequiresIt()
    {
        CabinetProvisioningService hostedService = CabinetProvisioningService.create(
            repository, realProperties, jdbc, new PlatformProperties(platform),
            new DeploymentProperties(DeploymentProperties.Mode.HOSTED));

        UUID accountId = UUID.randomUUID();
        UUID registrationId = seedRegistration(accountId, "hosted");

        ProvisioningResult initial = hostedService.provision(registrationId, accountId);
        assertEquals(ProvisioningStatus.ACTIVE, initial.status());
        assertEquals(1, count("cabinet_memberships", initial.cabinetId()));
        assertEquals(1, count("cabinet_subscriptions", initial.cabinetId()));

        ProvisioningResult replayed = hostedService.provision(registrationId, accountId);
        assertEquals(initial, replayed);
        assertEquals(1, count("cabinet_subscriptions", initial.cabinetId()));
    }

    @Test
    void missingRegistrationThrowsRegistrationNotFoundWithoutAllocatingCabinet()
    {
        CabinetProvisioningService localService = CabinetProvisioningService.create(
            repository, realProperties, jdbc, new PlatformProperties(platform),
            new DeploymentProperties(DeploymentProperties.Mode.LOCAL));

        int allocationsBefore = jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinet_schema_allocations", Integer.class);
        int cabinetsBefore = jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinets", Integer.class);

        CabinetProvisioningException failure = assertThrows(CabinetProvisioningException.class,
            () -> localService.provision(UUID.randomUUID(), UUID.randomUUID()));

        assertEquals("REGISTRATION_NOT_FOUND", failure.code());
        assertEquals(allocationsBefore, jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinet_schema_allocations", Integer.class));
        assertEquals(cabinetsBefore, jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinets", Integer.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void privilegedConnectionPassesConnectAndSocketTimeoutProperties() throws Exception
    {
        CabinetProvisioningProperties props = new CabinetProvisioningProperties(
            "jdbc:postgresql://synthetic.invalid/docukore_test", "synthetic_user", "synthetic_pass",
            Duration.ofSeconds(7), Duration.ofSeconds(4), Duration.ofSeconds(25), Duration.ofSeconds(50));
        CabinetRegistrationRepository mockRepo = mock(CabinetRegistrationRepository.class);
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        UUID registrationId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID cabinetId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        when(mockJdbc.query(anyString(), any(RowMapper.class), eq(registrationId))).thenReturn(List.of(accountId));
        when(mockRepo.allocate(registrationId))
            .thenReturn(new CabinetRegistrationRepository.Allocation(cabinetId, reservationId, 1L, "cabinet00001"));

        CabinetProvisioningService svc = CabinetProvisioningService.create(
            mockRepo, props, mockJdbc, new PlatformProperties("public"),
            new DeploymentProperties(DeploymentProperties.Mode.LOCAL));

        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class))
        {
            String expectedUrl = props.url();
            Properties[] captured = new Properties[1];
            driver.when(() -> DriverManager.getConnection(eq(expectedUrl), any(Properties.class)))
                .thenAnswer(invocation ->
                {
                    captured[0] = invocation.getArgument(1);
                    throw new SQLException("synthetic connect failure");
                });

            CabinetProvisioningException failure = assertThrows(CabinetProvisioningException.class,
                () -> svc.provision(registrationId, accountId));

            assertEquals("PROVISIONING_CONNECTION_FAILED", failure.code());
            Properties actual = captured[0];
            assertEquals("synthetic_user", actual.getProperty("user"));
            assertEquals("synthetic_pass", actual.getProperty("password"));
            assertEquals("4", actual.getProperty("connectTimeout"));
            assertEquals("50", actual.getProperty("socketTimeout"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectionInitFailureClosesConnectionWithoutMaskingOriginalFailure() throws Exception
    {
        CabinetProvisioningProperties props = new CabinetProvisioningProperties(
            "jdbc:postgresql://synthetic.invalid/docukore_test", "synthetic_user", "synthetic_pass",
            Duration.ofSeconds(7), Duration.ofSeconds(4), Duration.ofSeconds(25), Duration.ofSeconds(50));
        CabinetRegistrationRepository mockRepo = mock(CabinetRegistrationRepository.class);
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        UUID registrationId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID cabinetId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        when(mockJdbc.query(anyString(), any(RowMapper.class), eq(registrationId))).thenReturn(List.of(accountId));
        when(mockRepo.allocate(registrationId))
            .thenReturn(new CabinetRegistrationRepository.Allocation(cabinetId, reservationId, 2L, "cabinet00002"));

        Connection conn = mock(Connection.class);
        PreparedStatement stmt = mock(PreparedStatement.class);
        SQLException initFailure = new SQLException("synthetic set_config timeout failure");
        SQLException closeFailure = new SQLException("synthetic close failure");
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.execute()).thenThrow(initFailure);
        doThrow(closeFailure).when(conn).close();

        CabinetProvisioningService svc = CabinetProvisioningService.create(
            mockRepo, props, mockJdbc, new PlatformProperties("public"),
            new DeploymentProperties(DeploymentProperties.Mode.LOCAL));

        String expectedUrl = props.url();
        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class))
        {
            driver.when(() -> DriverManager.getConnection(eq(expectedUrl), any(Properties.class)))
                .thenReturn(conn);

            CabinetProvisioningException failure = assertThrows(CabinetProvisioningException.class,
                () -> svc.provision(registrationId, accountId));

            assertEquals("PROVISIONING_CONNECTION_FAILED", failure.code());
            verify(conn).close();
            verify(conn, never()).setNetworkTimeout(any(), eq(50_000));
            assertEquals(1, initFailure.getSuppressed().length);
            assertEquals(closeFailure, initFailure.getSuppressed()[0]);
        }
    }

    private UUID seedRegistration(UUID accountId, String deploymentMode)
    {
        UUID registrationId = UUID.randomUUID();
        String username = "localtrial_" + accountId.toString().replace("-", "");
        String email = "hosted".equals(deploymentMode) ? username + "@example.invalid" : null;
        jdbc.update("INSERT INTO " + quotedPlatform + ".users "
            + "(id, username, username_normalized, email, email_normalized, password_hash, full_name,"
            + " deployment_mode, created_at, activated_at, account_status, email_verified_at)"
            + " VALUES (?, ?, ?, ?, ?, 'fictional-not-a-login-hash', 'Fictional Doctor', ?,"
            + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'ACTIVE', CURRENT_TIMESTAMP)",
            accountId, username, username, email, email, deploymentMode);
        jdbc.update("INSERT INTO " + quotedPlatform
            + ".initial_cabinet_registrations (id, account_id, idempotency_key, cabinet_name) VALUES (?, ?, ?, ?)",
            registrationId, accountId, UUID.randomUUID(), "Fictional Cabinet " + registrationId);
        return registrationId;
    }

    private int count(String table, UUID cabinetId)
    {
        return jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + "." + table + " WHERE cabinet_id = ?",
            Integer.class, cabinetId);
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
}

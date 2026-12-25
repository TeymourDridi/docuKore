package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.platform.cabinet.CabinetRegistrationRepository;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Direct unit and real-PostgreSQL tests for {@link CabinetSchemaProvisioner} covering
 * receipt persistence, unreceipted namespace rejection, catalog OID mismatch, and Flyway failure/retry.
 */
class CabinetSchemaProvisionerTest
{
    /** Isolated migrated platform owned by this test class. */
    private static TestFixtures.OwnedPlatform ownedPlatform;
    /** Platform JDBC template. */
    private static JdbcTemplate jdbc;
    /** Isolated platform schema name. */
    private static String platform;
    /** Quoted platform schema identifier. */
    private static String quotedPlatform;
    /** Permanent allocation repository. */
    private static CabinetRegistrationRepository repository;
    /** Real provisioning properties targeting the test database. */
    private static CabinetProvisioningProperties properties;
    /** Collaborator under test. */
    private static CabinetSchemaProvisioner schemaProvisioner;
    /** Lock session used for real PostgreSQL connections. */
    private static ProvisioningLockSession lockSession;

    @BeforeAll
    static void openPlatform()
    {
        ownedPlatform = TestFixtures.createPlatform("schema_prov_platform");
        jdbc = ownedPlatform.jdbc();
        platform = ownedPlatform.schema();
        quotedPlatform = OwnedTestDatabase.identifier(platform);
        initializeFreshSequence();
        var manager = new DataSourceTransactionManager(ownedPlatform.migratorDataSource());
        var allocation = new TransactionTemplate(manager);
        allocation.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        repository = new CabinetRegistrationRepository(jdbc, allocation, new PlatformProperties(platform));
        properties = new CabinetProvisioningProperties(
            OwnedTestDatabase.jdbcUrl(), OwnedTestDatabase.username(), OwnedTestDatabase.password(),
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(45));
        schemaProvisioner = new CabinetSchemaProvisioner(properties, new PlatformProperties(platform));
        lockSession = new ProvisioningLockSession(properties, new PlatformProperties(platform));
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
    void createSchemaWithReceiptRejectsMissingNamespaceWhenReceiptAlreadyExists() throws Exception
    {
        Connection connection = mock(Connection.class);
        UUID cabinetId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        String schema = "cabinet00000";

        when(connection.prepareStatement(anyString())).thenAnswer(invocation ->
        {
            String sql = invocation.getArgument(0);
            PreparedStatement statement = mock(PreparedStatement.class);
            ResultSet row = mock(ResultSet.class);
            if (sql.startsWith("SELECT EXISTS") && sql.contains(".cabinet_schema_creation_receipts"))
            {
                when(row.next()).thenReturn(true, false);
                when(row.getBoolean(1)).thenReturn(true);
            } else if (sql.contains(".cabinet_schema_creation_receipts"))
            {
                when(row.next()).thenReturn(true, false);
                when(row.getObject("reservation_id")).thenReturn(reservationId);
                when(row.getLong("namespace_oid")).thenReturn(11L);
                when(row.getLong("owner_oid")).thenReturn(12L);
            } else if (sql.contains("pg_catalog.pg_namespace"))
            {
                when(row.next()).thenReturn(false);
            }
            when(statement.executeQuery()).thenReturn(row);
            return statement;
        });

        CabinetSchemaProvisioner unitProvisioner = new CabinetSchemaProvisioner(
            properties, new PlatformProperties("platform"));
        SQLException failure = assertThrows(SQLException.class,
            () -> unitProvisioner.createSchemaWithReceipt(connection, cabinetId, schema, reservationId));

        assertEquals("Receipted schema missing from catalog", failure.getMessage());
        verify(connection, never()).prepareStatement(startsWith("CREATE"));
        verify(connection, never()).prepareStatement(startsWith("INSERT"));
    }

    @Test
    void createSchemaWithReceiptRejectsExistingUnreceiptedNamespaceOnRealPostgres() throws Exception
    {
        UUID accountId = UUID.randomUUID();
        UUID registrationId = seedRegistration(accountId);
        var allocation = repository.allocate(registrationId);

        // Pre-create an unreceipted schema with the exact allocated name; provisioning must refuse to adopt it.
        jdbc.execute("CREATE SCHEMA " + OwnedTestDatabase.identifier(allocation.schemaName()));
        try (Connection conn = lockSession.openConnection())
        {
            conn.setAutoCommit(false);
            try
            {
                SQLException failure = assertThrows(SQLException.class,
                    () -> schemaProvisioner.createSchemaWithReceipt(
                        conn, allocation.cabinetId(), allocation.schemaName(), allocation.reservationId()));
                assertEquals("Existing schema has no creation receipt", failure.getMessage());
            } finally
            {
                conn.rollback();
            }
        }
        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinet_schema_creation_receipts WHERE cabinet_id = ?",
            Integer.class, allocation.cabinetId()));
    }

    @Test
    void verifyExistingSchemaReceiptRejectsCatalogOidMismatchAfterSchemaReplacement() throws Exception
    {
        UUID accountId = UUID.randomUUID();
        UUID registrationId = seedRegistration(accountId);
        var allocation = repository.allocate(registrationId);

        try (Connection conn = lockSession.openConnection())
        {
            conn.setAutoCommit(false);
            schemaProvisioner.createSchemaWithReceipt(
                conn, allocation.cabinetId(), allocation.schemaName(), allocation.reservationId());
            conn.commit();
        }

        // Replace the schema so pg_namespace assigns a new OID while the immutable receipt keeps the original OID.
        String quotedSchema = OwnedTestDatabase.identifier(allocation.schemaName());
        jdbc.execute("DROP SCHEMA " + quotedSchema);
        jdbc.execute("CREATE SCHEMA " + quotedSchema);

        try (Connection conn = lockSession.openConnection())
        {
            conn.setAutoCommit(false);
            try
            {
                SQLException failure = assertThrows(SQLException.class,
                    () -> schemaProvisioner.verifyExistingSchemaReceipt(
                        conn, allocation.cabinetId(), allocation.schemaName(), allocation.reservationId()));
                assertEquals("Schema catalog identity does not match creation receipt", failure.getMessage());
            } finally
            {
                conn.rollback();
            }
        }
    }

    @Test
    void initialProvisioningFlywayFailureRecordsFailureAndSubsequentRetryCompletes() throws Exception
    {
        UUID accountId = UUID.randomUUID();
        UUID registrationId = seedRegistration(accountId);
        var allocation = repository.allocate(registrationId);

        // Create schema and immutable receipt cleanly, then inject a conflicting view that causes tenant Flyway V10
        // to fail without modifying any migration files.
        try (Connection conn = lockSession.openConnection())
        {
            conn.setAutoCommit(false);
            schemaProvisioner.createSchemaWithReceipt(
                conn, allocation.cabinetId(), allocation.schemaName(), allocation.reservationId());
            conn.commit();
        }
        String quotedSchema = OwnedTestDatabase.identifier(allocation.schemaName());
        jdbc.execute("CREATE VIEW " + quotedSchema + ".patient_documents AS SELECT 1 AS conflict");

        CabinetProvisioningService service = CabinetProvisioningService.create(
            repository, properties, jdbc, new PlatformProperties(platform),
            new DeploymentProperties(DeploymentProperties.Mode.LOCAL));

        CabinetProvisioningException firstFailure = assertThrows(CabinetProvisioningException.class,
            () -> service.provision(registrationId, accountId));
        assertEquals("PROVISIONING_FAILED", firstFailure.code());
        assertEquals("PROVISIONING_FAILED", jdbc.queryForObject(
            "SELECT provisioning_status FROM " + quotedPlatform + ".cabinets WHERE id = ?",
            String.class, allocation.cabinetId()));
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinet_schema_creation_receipts WHERE cabinet_id = ?",
            Integer.class, allocation.cabinetId()));
        assertEquals(0, jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinet_memberships WHERE cabinet_id = ?",
            Integer.class, allocation.cabinetId()));

        // Remove the conflicting object and retry; permanent allocation and receipt are reused.
        jdbc.execute("DROP VIEW " + quotedSchema + ".patient_documents");
        ProvisioningResult recovered = service.provision(registrationId, accountId);
        assertEquals(new ProvisioningResult(allocation.cabinetId(), ProvisioningStatus.ACTIVE), recovered);
        assertEquals("ACTIVE", jdbc.queryForObject(
            "SELECT provisioning_status FROM " + quotedPlatform + ".cabinets WHERE id = ?",
            String.class, allocation.cabinetId()));
        assertEquals(TenantFlyway.LATEST_VERSION, jdbc.queryForObject(
            "SELECT migration_version FROM " + quotedPlatform + ".cabinets WHERE id = ?",
            String.class, allocation.cabinetId()));
        assertEquals(1, jdbc.queryForObject(
            "SELECT count(*) FROM " + quotedPlatform + ".cabinet_memberships WHERE cabinet_id = ?",
            Integer.class, allocation.cabinetId()));
        assertEquals(allocation, repository.allocate(registrationId));
    }

    @Test
    void validateTenantMigrationsRejectsFailedOrUnexpectedHistoryEntries() throws Exception
    {
        UUID accountId = UUID.randomUUID();
        UUID registrationId = seedRegistration(accountId);
        var allocation = repository.allocate(registrationId);

        try (Connection conn = lockSession.openConnection())
        {
            conn.setAutoCommit(false);
            schemaProvisioner.createSchemaWithReceipt(
                conn, allocation.cabinetId(), allocation.schemaName(), allocation.reservationId());
            conn.commit();
        }
        schemaProvisioner.applyTenantMigrations(allocation.schemaName());

        try (Connection conn = lockSession.openConnection())
        {
            schemaProvisioner.validateTenantMigrations(conn, allocation.schemaName());
        }

        // Inject a failed history row alongside the 12 applied rows; canonical completeness check must reject it.
        String quotedSchema = OwnedTestDatabase.identifier(allocation.schemaName());
        jdbc.update("INSERT INTO " + quotedSchema + ".flyway_schema_history_tenant "
            + "(installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) "
            + "VALUES (99, '99', 'unexpected failed row', 'SQL', 'V99__bad.sql', 0, 'docukore_test_runner', 1, false)");

        try (Connection conn = lockSession.openConnection())
        {
            CabinetProvisioningException failure = assertThrows(CabinetProvisioningException.class,
                () -> schemaProvisioner.validateTenantMigrations(conn, allocation.schemaName()));
            assertEquals("TENANT_MIGRATIONS_INCOMPLETE", failure.code());
        }
    }

    private UUID seedRegistration(UUID accountId)
    {
        UUID registrationId = UUID.randomUUID();
        String username = "schemaprov_" + accountId.toString().replace("-", "");
        jdbc.update("INSERT INTO " + quotedPlatform + ".users "
            + "(id, username, username_normalized, password_hash, full_name,"
            + " deployment_mode, created_at, activated_at, account_status, email_verified_at)"
            + " VALUES (?, ?, ?, 'fictional-not-a-login-hash', 'Fictional Doctor', 'local',"
            + " CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'ACTIVE', CURRENT_TIMESTAMP)",
            accountId, username, username);
        jdbc.update("INSERT INTO " + quotedPlatform
            + ".initial_cabinet_registrations (id, account_id, idempotency_key, cabinet_name) VALUES (?, ?, ?, ?)",
            registrationId, accountId, UUID.randomUUID(), "Fictional Schema Cabinet " + registrationId);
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
}

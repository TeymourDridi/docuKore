package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Direct unit and PostgreSQL tests for {@link ProvisioningLockSession} without reflection. */
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("java.sql.DriverManager")
class ProvisioningLockSessionTest
{
    /** Isolated migrated platform owned by this test class. */
    private static TestFixtures.OwnedPlatform ownedPlatform;
    /** Platform JDBC template on the isolated test schema. */
    private static JdbcTemplate jdbc;
    /** Quoted platform schema identifier. */
    private static String quotedPlatform;
    /** Real lock session under test. */
    private static ProvisioningLockSession lockSession;

    @BeforeAll
    static void openPlatform()
    {
        ownedPlatform = TestFixtures.createPlatform("lock_session_platform");
        jdbc = ownedPlatform.jdbc();
        quotedPlatform = OwnedTestDatabase.identifier(ownedPlatform.schema());
        CabinetProvisioningProperties properties = new CabinetProvisioningProperties(
            OwnedTestDatabase.jdbcUrl(), OwnedTestDatabase.username(), OwnedTestDatabase.password(),
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(45));
        lockSession = new ProvisioningLockSession(properties, new PlatformProperties(ownedPlatform.schema()));
    }

    @AfterAll
    static void closePlatform()
    {
        if (ownedPlatform != null)
        {
            ownedPlatform.close();
            ownedPlatform = null;
        }
    }

    @Test
    void advisoryLockKeySplittingMatchesPostgresClassIdAndObjId()
    {
        UUID cabinetId = UUID.fromString("fedcba98-7654-4321-89ab-cdef01234567");
        long key = ProvisioningLockSession.advisoryLockKey(cabinetId);
        assertEquals(cabinetId.getMostSignificantBits(), key);
        assertEquals(key >>> 32, ProvisioningLockSession.advisoryLockClassId(cabinetId));
        assertEquals(key & 0xffff_ffffL, ProvisioningLockSession.advisoryLockObjId(cabinetId));
    }

    @Test
    void openConnectionSetsDriverTimeoutsAndClosesOnInitFailure() throws Exception
    {
        CabinetProvisioningProperties props = new CabinetProvisioningProperties(
            "jdbc:postgresql://synthetic.invalid/docukore_test", "synthetic_user", "synthetic_pass",
            Duration.ofSeconds(9), Duration.ofSeconds(3), Duration.ofSeconds(20), Duration.ofSeconds(40));
        ProvisioningLockSession session = new ProvisioningLockSession(props, new PlatformProperties("public"));

        Connection conn = mock(Connection.class);
        PreparedStatement stmt = mock(PreparedStatement.class);
        SQLException initFailure = new SQLException("synthetic set_config failure");
        SQLException closeFailure = new SQLException("synthetic close failure");
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.execute()).thenThrow(initFailure);
        doThrow(closeFailure).when(conn).close();

        String expectedUrl = props.url();
        Properties[] captured = new Properties[1];
        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class))
        {
            driver.when(() -> DriverManager.getConnection(eq(expectedUrl), any(Properties.class)))
                .thenAnswer(invocation ->
                {
                    captured[0] = invocation.getArgument(1);
                    return conn;
                });

            SQLException thrown = assertThrows(SQLException.class, session::openConnection);
            assertEquals(initFailure, thrown);
            assertEquals("synthetic_user", captured[0].getProperty("user"));
            assertEquals("synthetic_pass", captured[0].getProperty("password"));
            assertEquals("3", captured[0].getProperty("connectTimeout"));
            assertEquals("40", captured[0].getProperty("socketTimeout"));
            verify(conn).close();
            assertEquals(1, thrown.getSuppressed().length);
            assertEquals(closeFailure, thrown.getSuppressed()[0]);
        }
    }

    @Test
    void openStartupMigrationConnectionSetsDriverBoundsWithoutApplyingOltpSessionTimeouts() throws Exception
    {
        CabinetProvisioningProperties props = new CabinetProvisioningProperties(
            "jdbc:postgresql://synthetic.invalid/docukore_test", "synthetic_user", "synthetic_pass",
            Duration.ofSeconds(9), Duration.ofSeconds(4), Duration.ofSeconds(25), Duration.ofSeconds(55));
        ProvisioningLockSession session = new ProvisioningLockSession(props, new PlatformProperties("public"));

        Connection conn = mock(Connection.class);
        String expectedUrl = props.url();
        Properties[] captured = new Properties[1];
        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class))
        {
            driver.when(() -> DriverManager.getConnection(eq(expectedUrl), any(Properties.class)))
                .thenAnswer(invocation ->
                {
                    captured[0] = invocation.getArgument(1);
                    return conn;
                });

            Connection opened = session.openStartupMigrationConnection();
            assertEquals(conn, opened);
            assertEquals("synthetic_user", captured[0].getProperty("user"));
            assertEquals("synthetic_pass", captured[0].getProperty("password"));
            assertEquals("4", captured[0].getProperty("connectTimeout"));
            assertEquals("55", captured[0].getProperty("socketTimeout"));
            verifyNoInteractions(conn);
        }
    }

    @Test
    void startupMigrationConnectionOnRealPostgresIsUnpooledCallerOwnedAndAvoidsOltpTimeouts() throws Exception
    {
        try (Connection provisioning = lockSession.openConnection();
             Connection startupFirst = lockSession.openStartupMigrationConnection();
             Connection startupSecond = lockSession.openStartupMigrationConnection())
        {
            assertEquals("30s", querySetting(provisioning, "statement_timeout"));
            assertEquals("2s", querySetting(provisioning, "lock_timeout"));

            assertEquals("0", querySetting(startupFirst, "statement_timeout"));
            assertEquals("0", querySetting(startupFirst, "lock_timeout"));
            assertTrue(startupFirst.getAutoCommit());
            assertNotEquals(queryBackendPid(startupFirst), queryBackendPid(startupSecond),
                "Startup connections must be distinct unpooled physical PostgreSQL backends");
        }

        Connection closedByCaller = lockSession.openStartupMigrationConnection();
        assertFalse(closedByCaller.isClosed());
        closedByCaller.close();
        assertTrue(closedByCaller.isClosed());
    }

    @Test
    void acquireStartupAdvisoryLockWaitsPastShortSocketTimeoutAndAcquiresOnceReleased() throws Exception
    {
        CabinetProvisioningProperties shortSocketProps = new CabinetProvisioningProperties(
            OwnedTestDatabase.jdbcUrl(), OwnedTestDatabase.username(), OwnedTestDatabase.password(),
            Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(1));
        ProvisioningLockSession shortSocketSession = new ProvisioningLockSession(
            shortSocketProps, new PlatformProperties(ownedPlatform.schema()));

        UUID cabinetId = UUID.randomUUID();
        CountDownLatch holderLocked = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newSingleThreadExecutor();
             Connection startup = shortSocketSession.openStartupMigrationConnection())
        {
            Future<Void> holderTask = executor.submit(() ->
            {
                try (Connection holder = shortSocketSession.openStartupMigrationConnection())
                {
                    assertTrue(shortSocketSession.tryAcquireAdvisoryLock(holder, cabinetId));
                    holderLocked.countDown();
                    assertTrue(releaseHolder.await(10, TimeUnit.SECONDS));
                }
                return null;
            });

            assertTrue(holderLocked.await(5, TimeUnit.SECONDS));

            // Hold the lock longer than the 1-second socketTimeout, proving bounded non-blocking polling
            // survives socketTimeout without dying, and acquires cleanly once the holder closes.
            Thread unlocker = Thread.ofPlatform().start(() ->
            {
                try
                {
                    long deadline = System.nanoTime() + Duration.ofMillis(1300).toNanos();
                    while (System.nanoTime() < deadline)
                    {
                        Thread.onSpinWait();
                    }
                } finally
                {
                    releaseHolder.countDown();
                }
            });

            boolean acquired = shortSocketSession.acquireStartupAdvisoryLock(
                startup, cabinetId, Duration.ofSeconds(5), Duration.ofMillis(50));
            unlocker.join(5_000);
            holderTask.get(5, TimeUnit.SECONDS);

            assertTrue(acquired, "Startup lock wait must outlive the 1s socketTimeout and acquire the lock");
            shortSocketSession.requireAdvisoryLock(startup, cabinetId);
        }
    }

    @Test
    void acquireStartupAdvisoryLockReturnsFalseWithoutOwnershipWhenMaxWaitExpires() throws Exception
    {
        UUID cabinetId = UUID.randomUUID();
        try (Connection holder = lockSession.openStartupMigrationConnection();
             Connection contender = lockSession.openStartupMigrationConnection())
        {
            assertTrue(lockSession.tryAcquireAdvisoryLock(holder, cabinetId));
            boolean acquired = lockSession.acquireStartupAdvisoryLock(
                contender, cabinetId, Duration.ofMillis(180), Duration.ofMillis(40));
            assertFalse(acquired);
            assertEquals("PROVISIONING_LOCK_LOST", assertThrows(CabinetProvisioningException.class,
                () -> lockSession.requireAdvisoryLock(contender, cabinetId)).code());
            lockSession.requireAdvisoryLock(holder, cabinetId);
        }
    }

    @Test
    void acquireStartupAdvisoryLockPreservesInterruptFlagAndPropagatesClosedConnectionFailure() throws Exception
    {
        UUID cabinetId = UUID.randomUUID();
        CountDownLatch enteredWait = new CountDownLatch(1);

        try (Connection holder = lockSession.openStartupMigrationConnection();
             Connection contender = lockSession.openStartupMigrationConnection();
             ExecutorService executor = Executors.newSingleThreadExecutor())
        {
            assertTrue(lockSession.tryAcquireAdvisoryLock(holder, cabinetId));

            Future<Boolean> interruptedFlagObserved = executor.submit(() ->
            {
                enteredWait.countDown();
                try
                {
                    lockSession.acquireStartupAdvisoryLock(
                        contender, cabinetId, Duration.ofSeconds(10), Duration.ofMillis(200));
                    return false;
                } catch (InterruptedException expected)
                {
                    return Thread.currentThread().isInterrupted();
                }
            });

            assertTrue(enteredWait.await(5, TimeUnit.SECONDS));
            executor.shutdownNow();
            assertTrue(interruptedFlagObserved.get(5, TimeUnit.SECONDS),
                "Thread interrupt status must remain set when acquireStartupAdvisoryLock throws InterruptedException");
        }

        Connection closedConn = lockSession.openStartupMigrationConnection();
        closedConn.close();
        assertThrows(SQLException.class, () -> lockSession.acquireStartupAdvisoryLock(
            closedConn, cabinetId, Duration.ofSeconds(1), Duration.ofMillis(50)));
    }

    @Test
    void advisoryLockAcquisitionObservationAndLostLockRejectionWorkOnRealPostgres() throws Exception
    {
        UUID cabinetId = UUID.randomUUID();
        try (Connection holder = lockSession.openConnection();
             Connection contender = lockSession.openConnection())
        {
            assertTrue(lockSession.tryAcquireAdvisoryLock(holder, cabinetId));
            lockSession.requireAdvisoryLock(holder, cabinetId);
            assertFalse(lockSession.tryAcquireAdvisoryLock(contender, cabinetId));
            assertEquals("PROVISIONING_LOCK_LOST", assertThrows(CabinetProvisioningException.class,
                () -> lockSession.requireAdvisoryLock(contender, cabinetId)).code());

            try (PreparedStatement unlock = holder.prepareStatement("SELECT pg_advisory_unlock(?)"))
            {
                unlock.setLong(1, ProvisioningLockSession.advisoryLockKey(cabinetId));
                unlock.execute();
            }
            assertEquals("PROVISIONING_LOCK_LOST", assertThrows(CabinetProvisioningException.class,
                () -> lockSession.requireAdvisoryLock(holder, cabinetId)).code());
            assertTrue(lockSession.tryAcquireAdvisoryLock(contender, cabinetId));
        }
    }

    @Test
    void requireAttemptOwnershipEnforcesBothLockAndMatchingProvisioningAttempt() throws Exception
    {
        UUID cabinetId = seedCabinet("PROVISIONING");
        UUID attemptId = UUID.randomUUID();
        jdbc.update("UPDATE " + quotedPlatform
            + ".cabinets SET provisioning_attempt_id = ? WHERE id = ?", attemptId, cabinetId);

        try (Connection holder = lockSession.openConnection();
             Connection stranger = lockSession.openConnection())
        {
            assertTrue(lockSession.tryAcquireAdvisoryLock(holder, cabinetId));
            lockSession.requireAttemptOwnership(holder, cabinetId, attemptId);
            assertEquals("PROVISIONING_LOCK_LOST", assertThrows(CabinetProvisioningException.class,
                () -> lockSession.requireAttemptOwnership(stranger, cabinetId, attemptId)).code());
            assertEquals("PROVISIONING_ATTEMPT_MISMATCH", assertThrows(CabinetProvisioningException.class,
                () -> lockSession.requireAttemptOwnership(holder, cabinetId, UUID.randomUUID())).code());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "ACTIVE", "PROVISIONING_FAILED"})
    void requireAttemptOwnershipRejectsNonProvisioningStatuses(String status) throws Exception
    {
        UUID cabinetId = seedCabinet(status);
        UUID attemptId = UUID.randomUUID();
        jdbc.update("UPDATE " + quotedPlatform
            + ".cabinets SET provisioning_attempt_id = ? WHERE id = ?", attemptId, cabinetId);

        try (Connection holder = lockSession.openConnection())
        {
            assertTrue(lockSession.tryAcquireAdvisoryLock(holder, cabinetId));
            assertEquals("PROVISIONING_ATTEMPT_MISMATCH", assertThrows(CabinetProvisioningException.class,
                () -> lockSession.requireAttemptOwnership(holder, cabinetId, attemptId)).code());
        }
    }

    private static String querySetting(Connection conn, String setting) throws SQLException
    {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT pg_catalog.current_setting(?)"))
        {
            stmt.setString(1, setting);
            try (ResultSet rs = stmt.executeQuery())
            {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private static int queryBackendPid(Connection conn) throws SQLException
    {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT pg_catalog.pg_backend_pid()");
             ResultSet rs = stmt.executeQuery())
        {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private UUID seedCabinet(String status)
    {
        UUID userId = TestFixtures.createUser(jdbc, ownedPlatform.schema());
        UUID cabinetId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        long seq = jdbc.queryForObject(
            "SELECT nextval('" + quotedPlatform + ".cabinet_schema_number_seq')", Long.class);
        String schemaName = String.format("cabinet%05d", seq);
        jdbc.update("INSERT INTO " + quotedPlatform + ".cabinet_schema_allocations "
            + "(reservation_id, cabinet_id, allocation_kind, schema_number, schema_name, allocated_at) "
            + "VALUES (?, ?, 'SEQUENTIAL', ?, ?, CURRENT_TIMESTAMP)",
            reservationId, cabinetId, seq, schemaName);
        jdbc.update("INSERT INTO " + quotedPlatform
            + ".cabinets (id, owner_id, name, schema_name, provisioning_status, created_at) "
            + "VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)",
            cabinetId, userId, "Fictional Lock Cabinet " + cabinetId, schemaName, status);
        return cabinetId;
    }
}

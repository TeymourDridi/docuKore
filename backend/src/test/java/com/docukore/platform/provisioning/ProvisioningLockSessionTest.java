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
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;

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
import static org.mockito.Mockito.verify;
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
            assertEquals("3", captured[0].getProperty("connectTimeout"));
            assertEquals("40", captured[0].getProperty("socketTimeout"));
            verify(conn).close();
            assertEquals(1, thrown.getSuppressed().length);
            assertEquals(closeFailure, thrown.getSuppressed()[0]);
        }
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

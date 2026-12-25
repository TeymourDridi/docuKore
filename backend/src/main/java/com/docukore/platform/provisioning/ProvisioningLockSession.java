package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.PlatformProperties;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;

/**
 * Privileged unpooled connection factory and shared per-cabinet PostgreSQL session advisory-lock protocol.
 *
 * <p>Callers always own the lifetime and transaction boundaries of returned connections. Advisory locks
 * are session-scoped on dedicated unpooled connections and are never returned to the runtime pool.
 */
@Component
class ProvisioningLockSession
{
    /** Non-reentrant observation of a granted exclusive session advisory lock on the current backend. */
    static final String OWNS_ADVISORY_LOCK_PREDICATE =
        "EXISTS (SELECT 1 FROM pg_catalog.pg_locks "
            + "WHERE locktype = 'advisory' AND granted AND mode = 'ExclusiveLock' "
            + "AND pid = pg_catalog.pg_backend_pid() "
            + "AND database = (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database()) "
            + "AND classid::bigint = ? AND objid::bigint = ? AND objsubid = 1)";

    /** Dedicated privileged credentials and bounded connection/statement/lock timeouts. */
    private final CabinetProvisioningProperties properties;

    /** Validated, double-quoted platform schema identifier. */
    private final String quotedPlatformSchema;

    ProvisioningLockSession(CabinetProvisioningProperties properties, PlatformProperties platform)
    {
        this.properties = Objects.requireNonNull(properties, "Provisioning properties are required");
        String schema = Objects.requireNonNull(platform, "Platform properties are required").schema();
        this.quotedPlatformSchema = '"' + schema + '"';
    }

    /**
     * Computes the stable 64-bit per-cabinet advisory lock key shared with {@link TenantStartupMigrations}.
     *
     * @param cabinetId the cabinet UUID
     * @return the bigint lock key
     */
    static long advisoryLockKey(UUID cabinetId)
    {
        return cabinetId.getMostSignificantBits();
    }

    /**
     * Upper 32 bits of the advisory lock key matching PostgreSQL {@code pg_locks.classid}.
     *
     * @param cabinetId the cabinet UUID
     * @return unsigned upper 32-bit value
     */
    static long advisoryLockClassId(UUID cabinetId)
    {
        return advisoryLockKey(cabinetId) >>> 32;
    }

    /**
     * Lower 32 bits of the advisory lock key matching PostgreSQL {@code pg_locks.objid}.
     *
     * @param cabinetId the cabinet UUID
     * @return unsigned lower 32-bit value
     */
    static long advisoryLockObjId(UUID cabinetId)
    {
        return advisoryLockKey(cabinetId) & 0xffff_ffffL;
    }

    /**
     * Opens a dedicated, unpooled privileged physical connection configured with bounded timeouts.
     * The caller owns closing the returned connection and managing its transaction boundaries.
     * If session timeout initialization fails, the connection is closed before rethrowing.
     *
     * @return newly opened physical connection (auto-commit unchanged from driver default)
     * @throws SQLException if connecting or applying session timeouts fails
     */
    Connection openConnection() throws SQLException
    {
        Properties driverProperties = new Properties();
        driverProperties.setProperty("user", properties.username());
        driverProperties.setProperty("password", properties.password());
        driverProperties.setProperty("connectTimeout", String.valueOf(properties.connectTimeout().toSeconds()));
        driverProperties.setProperty("socketTimeout", String.valueOf(properties.networkTimeout().toSeconds()));

        Connection conn = DriverManager.getConnection(properties.url(), driverProperties);
        try
        {
            int statementTimeoutMs = Math.toIntExact(properties.statementTimeout().toMillis());
            int lockTimeoutMs = Math.toIntExact(properties.lockTimeout().toMillis());

            try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT pg_catalog.set_config('statement_timeout', ?, false)"))
            {
                stmt.setString(1, String.valueOf(statementTimeoutMs));
                stmt.execute();
            }
            try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT pg_catalog.set_config('lock_timeout', ?, false)"))
            {
                stmt.setString(1, String.valueOf(lockTimeoutMs));
                stmt.execute();
            }
            return conn;
        } catch (SQLException | RuntimeException failure)
        {
            try
            {
                conn.close();
            } catch (SQLException closeFailure)
            {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /**
     * Attempts non-blocking acquisition of the per-cabinet session advisory lock on {@code conn}.
     *
     * @param conn      the caller-owned dedicated physical connection
     * @param cabinetId the cabinet UUID
     * @return true if this session acquired the lock, false if another session holds it
     * @throws SQLException if the lock statement fails
     */
    boolean tryAcquireAdvisoryLock(Connection conn, UUID cabinetId) throws SQLException
    {
        long lockKey = advisoryLockKey(cabinetId);
        try (PreparedStatement stmt = conn.prepareStatement("SELECT pg_try_advisory_lock(?)"))
        {
            stmt.setLong(1, lockKey);
            try (ResultSet rs = stmt.executeQuery())
            {
                if (rs.next())
                {
                    return rs.getBoolean(1);
                }
                throw new SQLException("Advisory lock query returned no result");
            }
        }
    }

    /**
     * Observes {@code pg_catalog.pg_locks} non-reentrantly to verify {@code conn} still owns
     * the exclusive session advisory lock for {@code cabinetId}. Does not change transaction state.
     *
     * @param conn      the lock-owning physical connection
     * @param cabinetId the cabinet UUID
     * @throws SQLException                 if querying {@code pg_locks} fails
     * @throws CabinetProvisioningException with {@code PROVISIONING_LOCK_LOST} if lock is absent
     */
    void requireAdvisoryLock(Connection conn, UUID cabinetId) throws SQLException
    {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT " + OWNS_ADVISORY_LOCK_PREDICATE))
        {
            stmt.setLong(1, advisoryLockClassId(cabinetId));
            stmt.setLong(2, advisoryLockObjId(cabinetId));
            try (ResultSet rs = stmt.executeQuery())
            {
                if (!rs.next() || !rs.getBoolean(1))
                {
                    throw new CabinetProvisioningException("PROVISIONING_LOCK_LOST");
                }
            }
        }
    }

    /**
     * Verifies both session advisory lock ownership and exact {@code PROVISIONING} attempt UUID fencing
     * using a plain read (no row locks held across separate Flyway connections).
     *
     * @param conn      the lock-owning physical connection
     * @param cabinetId the cabinet UUID
     * @param attemptId the claimed attempt UUID
     * @throws SQLException                 if database reads fail
     * @throws CabinetProvisioningException with {@code PROVISIONING_LOCK_LOST} or {@code PROVISIONING_ATTEMPT_MISMATCH}
     */
    void requireAttemptOwnership(Connection conn, UUID cabinetId, UUID attemptId) throws SQLException
    {
        requireAdvisoryLock(conn, cabinetId);
        try (PreparedStatement stmt = conn.prepareStatement(
            "SELECT provisioning_status, provisioning_attempt_id FROM " + quotedPlatformSchema
                + ".cabinets WHERE id = ?"))
        {
            stmt.setObject(1, cabinetId);
            try (ResultSet rs = stmt.executeQuery())
            {
                if (!rs.next() || !"PROVISIONING".equals(rs.getString("provisioning_status"))
                    || !attemptId.equals(rs.getObject("provisioning_attempt_id")))
                {
                    throw new CabinetProvisioningException("PROVISIONING_ATTEMPT_MISMATCH");
                }
            }
        }
    }
}

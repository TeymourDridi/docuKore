package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.platform.DatabaseRoleVerifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Platform-schema provisioning state transitions, ordered row locking, attempt claims,
 * failure recording, ACTIVE replay verification, and atomic cabinet finalization.
 *
 * <p>Lock ordering is always {@code users -> initial_cabinet_registrations -> cabinets}.
 * Transaction boundaries remain explicit:
 * <ul>
 *   <li>{@link #claimAttempt} opens, commits, and closes its own independent privileged connection {@code C}
 *       while verifying {@code lockConn} ({@code L}) still owns the session advisory lock.</li>
 *   <li>{@link #recordFailure} opens, commits, and closes its own independent privileged connection {@code F}
 *       fenced by {@code attemptId} and {@code PROVISIONING} status.</li>
 *   <li>{@link #readCabinetStatus}, {@link #validateCompleted}, and {@link #finalizeCabinet} execute inside
 *       the caller's transaction on {@code lockConn} ({@code L}) without committing or closing {@code L}.</li>
 * </ul>
 */
@Component
class CabinetProvisioningLedger
{
    /** Fixed 720-hour HOSTED initial trial duration enforced by platform check constraint. */
    private static final long TRIAL_DURATION_SECONDS = 720L * 3600L;

    /** Runtime pooled JDBC template for pre-allocation ownership reads. */
    private final JdbcTemplate platformJdbc;

    /** Validated, double-quoted platform schema identifier. */
    private final String quotedPlatformSchema;

    /** Deployment mode (LOCAL skips trial subscription creation and validation). */
    private final DeploymentProperties deploymentProperties;

    /** Privileged connection factory and advisory-lock/attempt-fencing protocol. */
    private final ProvisioningLockSession lockSession;

    /** Tenant schema receipt and migration history validator. */
    private final CabinetSchemaProvisioner schemaProvisioner;

    /** Clock for deterministic HOSTED trial timestamps. */
    private final Clock clock;

    CabinetProvisioningLedger(
        JdbcTemplate platformJdbc,
        PlatformProperties platform,
        DeploymentProperties deploymentProperties,
        ProvisioningLockSession lockSession,
        CabinetSchemaProvisioner schemaProvisioner,
        Clock clock)
    {
        this.platformJdbc = Objects.requireNonNull(platformJdbc, "Platform JDBC template is required");
        String schema = Objects.requireNonNull(platform, "Platform properties are required").schema();
        this.quotedPlatformSchema = '"' + schema + '"';
        this.deploymentProperties = Objects.requireNonNull(deploymentProperties, "Deployment properties are required");
        this.lockSession = Objects.requireNonNull(lockSession, "Provisioning lock session is required");
        this.schemaProvisioner = Objects.requireNonNull(schemaProvisioner, "Cabinet schema provisioner is required");
        this.clock = Objects.requireNonNull(clock, "Clock is required");
    }

    /**
     * Verifies pre-allocation ownership of the original registration on the runtime pooled datasource
     * before any permanent sequential allocation can run.
     *
     * @param registrationId original registration UUID
     * @param accountId      authenticated or registration-owning account UUID
     */
    void validateAccountOwnsRegistration(UUID registrationId, UUID accountId)
    {
        List<UUID> owners = platformJdbc.query(
            "SELECT account_id FROM " + quotedPlatformSchema + ".initial_cabinet_registrations WHERE id = ?",
            (rs, rowNum) -> rs.getObject(1, UUID.class), registrationId);
        if (owners.isEmpty())
        {
            throw new CabinetProvisioningException("REGISTRATION_NOT_FOUND");
        }
        if (owners.size() != 1)
        {
            throw new CabinetProvisioningException("REGISTRATION_CABINET_MISMATCH");
        }
        UUID regAccountId = owners.getFirst();
        if (regAccountId == null)
        {
            throw new CabinetProvisioningException("REGISTRATION_NOT_FOUND");
        }
        if (!accountId.equals(regAccountId))
        {
            throw new CabinetProvisioningException("ACCOUNT_DOES_NOT_OWN_REGISTRATION");
        }
    }

    /**
     * Reads the current {@code provisioning_status} of {@code cabinetId} on {@code lockConn} without row locks.
     *
     * @param lockConn  caller-owned lock-holding physical connection
     * @param cabinetId allocated cabinet UUID
     * @return current provisioning status string
     * @throws SQLException                 if the query fails
     * @throws CabinetProvisioningException with {@code CABINET_NOT_FOUND} if the cabinet row is absent
     */
    String readCabinetStatus(Connection lockConn, UUID cabinetId) throws SQLException
    {
        try (PreparedStatement statusStmt = lockConn.prepareStatement(
            "SELECT provisioning_status FROM " + quotedPlatformSchema + ".cabinets WHERE id = ?"))
        {
            statusStmt.setObject(1, cabinetId);
            try (ResultSet rs = statusStmt.executeQuery())
            {
                if (!rs.next())
                {
                    throw new CabinetProvisioningException("CABINET_NOT_FOUND");
                }
                return rs.getString(1);
            }
        }
    }

    /**
     * Validates an already-ACTIVE cabinet under ordered row locks on {@code lockConn} without modifying data.
     * The caller owns committing {@code lockConn} after this method returns.
     *
     * @param lockConn      caller-owned lock-holding physical connection
     * @param cabinetId     allocated cabinet UUID
     * @param accountId     expected owner account UUID
     * @param schemaName    allocated tenant schema name
     * @param reservationId permanent reservation UUID
     * @throws SQLException                 if JDBC reads fail
     * @throws CabinetProvisioningException if any ACTIVE completion invariant is violated
     */
    void validateCompleted(Connection lockConn, UUID cabinetId, UUID accountId, String schemaName, UUID reservationId)
        throws SQLException
    {
        lockActiveAccount(lockConn, accountId);
        lockRegistrationByCabinet(lockConn, cabinetId, accountId);
        LockedCabinet cabinet = lockCabinet(lockConn, cabinetId, accountId, schemaName);
        if (!"ACTIVE".equals(cabinet.provisioningStatus()))
        {
            throw new CabinetProvisioningException("CABINET_NOT_ACTIVE");
        }

        schemaProvisioner.verifyExistingSchemaReceipt(lockConn, cabinetId, schemaName, reservationId);
        schemaProvisioner.validateTenantMigrations(lockConn, schemaName);
        DatabaseRoleVerifier.verifyTenantAccess(lockConn, schemaName);
        requireActiveMembership(lockConn, cabinetId, accountId);
        if (!deploymentProperties.local())
        {
            requireTrialSubscription(lockConn, cabinetId);
        }
        lockSession.requireAdvisoryLock(lockConn, cabinetId);
    }

    /**
     * Opens an independent unpooled privileged connection {@code C}, rechecks account eligibility and registration
     * linkage under ordered row locks, verifies {@code lockConn} still holds the session advisory lock, writes a
     * fresh {@code PROVISIONING} attempt UUID, and commits {@code C} before returning.
     *
     * @param lockConn       caller-owned lock-holding physical connection {@code L}
     * @param registrationId original registration UUID
     * @param cabinetId      allocated cabinet UUID
     * @param accountId      expected owner account UUID
     * @param schemaName     allocated tenant schema name
     * @return committed attempt UUID
     * @throws SQLException if connection {@code C} or claim SQL fails
     */
    UUID claimAttempt(Connection lockConn, UUID registrationId, UUID cabinetId, UUID accountId, String schemaName)
        throws SQLException
    {
        try (Connection claimConn = lockSession.openConnection())
        {
            claimConn.setAutoCommit(false);
            try
            {
                UUID attemptId = claimAttemptOnConnection(
                    claimConn, lockConn, registrationId, cabinetId, accountId, schemaName);
                claimConn.commit();
                return attemptId;
            } catch (SQLException | RuntimeException failure)
            {
                try
                {
                    claimConn.rollback();
                } catch (SQLException rollbackFailure)
                {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    /**
     * Finalizes cabinet activation inside the caller's transaction on {@code lockConn}: locks account,
     * registration, and cabinet in order, re-verifies attempt fencing, migrations, runtime grants, and
     * immutable creation receipt, inserts {@code OWNER/DOCTOR} membership, inserts the 720-hour HOSTED trial
     * subscription when in HOSTED mode, and transitions the cabinet to {@code ACTIVE}/{@code READY}.
     * The caller owns committing {@code lockConn}.
     *
     * @param lockConn      caller-owned lock-holding physical connection {@code L}
     * @param cabinetId     allocated cabinet UUID
     * @param accountId     owner account UUID
     * @param schemaName    allocated tenant schema name
     * @param reservationId permanent reservation UUID
     * @param attemptId     claimed attempt UUID
     * @throws SQLException if any finalization SQL statement fails
     */
    void finalizeCabinet(Connection lockConn, UUID cabinetId, UUID accountId, String schemaName,
                         UUID reservationId, UUID attemptId) throws SQLException
    {
        lockActiveAccount(lockConn, accountId);
        lockRegistrationByCabinet(lockConn, cabinetId, accountId);
        LockedCabinet cabinet = lockCabinet(lockConn, cabinetId, accountId, schemaName);
        if (!"PROVISIONING".equals(cabinet.provisioningStatus()))
        {
            throw new CabinetProvisioningException("CABINET_NOT_ELIGIBLE");
        }
        if (!attemptId.equals(cabinet.attemptId()))
        {
            throw new CabinetProvisioningException("PROVISIONING_ATTEMPT_MISMATCH");
        }

        lockSession.requireAdvisoryLock(lockConn, cabinetId);
        schemaProvisioner.validateTenantMigrations(lockConn, schemaName);
        DatabaseRoleVerifier.verifyTenantAccess(lockConn, schemaName);
        schemaProvisioner.verifyExistingSchemaReceipt(lockConn, cabinetId, schemaName, reservationId);

        lockSession.requireAttemptOwnership(lockConn, cabinetId, attemptId);
        UUID membershipId = UUID.randomUUID();
        try (PreparedStatement membershipStmt = lockConn.prepareStatement(
            "INSERT INTO " + quotedPlatformSchema
                + ".cabinet_memberships (id, cabinet_id, user_id, membership_role, staff_type, status) "
                + "VALUES (?, ?, ?, 'OWNER', 'DOCTOR', 'ACTIVE')"))
        {
            membershipStmt.setObject(1, membershipId);
            membershipStmt.setObject(2, cabinetId);
            membershipStmt.setObject(3, accountId);
            membershipStmt.executeUpdate();
        }

        lockSession.requireAttemptOwnership(lockConn, cabinetId, attemptId);
        if (!deploymentProperties.local())
        {
            UUID subscriptionId = UUID.randomUUID();
            Instant now = clock.instant();
            Instant trialEnd = now.plusSeconds(TRIAL_DURATION_SECONDS);
            try (PreparedStatement subscriptionStmt = lockConn.prepareStatement(
                "INSERT INTO " + quotedPlatformSchema
                    + ".cabinet_subscriptions (id, cabinet_id, subscription_status, trial_started_at, trial_ends_at) "
                    + "VALUES (?, ?, 'TRIAL', ?, ?)"))
            {
                subscriptionStmt.setObject(1, subscriptionId);
                subscriptionStmt.setObject(2, cabinetId);
                subscriptionStmt.setTimestamp(3, Timestamp.from(now));
                subscriptionStmt.setTimestamp(4, Timestamp.from(trialEnd));
                subscriptionStmt.executeUpdate();
            }
        }

        lockSession.requireAttemptOwnership(lockConn, cabinetId, attemptId);
        try (PreparedStatement activateStmt = lockConn.prepareStatement(
            "UPDATE " + quotedPlatformSchema
                + ".cabinets SET provisioning_status = 'ACTIVE', provisioned_at = CURRENT_TIMESTAMP, "
                + "migration_status = 'READY', migration_finished_at = CURRENT_TIMESTAMP, "
                + "migration_version = ? "
                + "WHERE id = ? AND provisioning_attempt_id = ? AND provisioning_status = 'PROVISIONING'"))
        {
            activateStmt.setString(1, TenantFlyway.LATEST_VERSION);
            activateStmt.setObject(2, cabinetId);
            activateStmt.setObject(3, attemptId);
            int updated = activateStmt.executeUpdate();
            if (updated != 1)
            {
                throw new CabinetProvisioningException("PROVISIONING_ATTEMPT_MISMATCH");
            }
        }
    }

    /**
     * Records a sanitized failure code on an independent privileged connection {@code F}, fenced by
     * {@code attemptId} and {@code PROVISIONING} status so stale attempts never overwrite a successor.
     *
     * @param cabinetId     allocated cabinet UUID
     * @param attemptId     claimed attempt UUID
     * @param sanitizedCode bounded sanitized error code to persist in {@code last_provisioning_error}
     * @throws SQLException if opening {@code F} or committing the failure update fails
     */
    void recordFailure(UUID cabinetId, UUID attemptId, String sanitizedCode) throws SQLException
    {
        try (Connection failureConn = lockSession.openConnection())
        {
            failureConn.setAutoCommit(false);
            try
            {
                try (PreparedStatement stmt = failureConn.prepareStatement(
                    "UPDATE " + quotedPlatformSchema
                        + ".cabinets SET provisioning_status = 'PROVISIONING_FAILED', "
                        + "last_provisioning_error = ? WHERE id = ? "
                        + "AND provisioning_attempt_id = ? AND provisioning_status = 'PROVISIONING'"))
                {
                    stmt.setString(1, sanitizedCode);
                    stmt.setObject(2, cabinetId);
                    stmt.setObject(3, attemptId);
                    stmt.executeUpdate();
                }
                failureConn.commit();
            } catch (SQLException | RuntimeException recordFailure)
            {
                try
                {
                    failureConn.rollback();
                } catch (SQLException rollbackFailure)
                {
                    recordFailure.addSuppressed(rollbackFailure);
                }
                throw recordFailure;
            }
        }
    }

    private UUID claimAttemptOnConnection(Connection claimConn, Connection lockConn, UUID registrationId,
                                          UUID cabinetId, UUID accountId, String schemaName) throws SQLException
    {
        LockedAccount account = lockEligibleAccount(claimConn, accountId);
        if (!"local".equals(account.deploymentMode()) && !"hosted".equals(account.deploymentMode()))
        {
            throw new CabinetProvisioningException("ACCOUNT_NOT_ELIGIBLE");
        }
        if ("hosted".equals(account.deploymentMode()) && !account.emailVerified())
        {
            throw new CabinetProvisioningException("EMAIL_VERIFICATION_REQUIRED");
        }

        lockRegistrationById(claimConn, registrationId, cabinetId, accountId);
        LockedCabinet cabinet = lockCabinet(claimConn, cabinetId, accountId, schemaName);
        String status = cabinet.provisioningStatus();
        if (!"PENDING".equals(status) && !"PROVISIONING_FAILED".equals(status) && !"PROVISIONING".equals(status))
        {
            throw new CabinetProvisioningException("CABINET_NOT_ELIGIBLE");
        }

        // Verify L still owns the session advisory lock while C holds all three row locks.
        lockSession.requireAdvisoryLock(lockConn, cabinetId);
        UUID attemptId = UUID.randomUUID();
        try (PreparedStatement stmt = claimConn.prepareStatement(
            "UPDATE " + quotedPlatformSchema + ".cabinets "
                + "SET provisioning_status = 'PROVISIONING', "
                + "provisioning_attempt_id = ?, last_provisioning_error = NULL "
                + "WHERE id = ? "
                + "AND provisioning_status IN ('PENDING', 'PROVISIONING_FAILED', 'PROVISIONING')"))
        {
            stmt.setObject(1, attemptId);
            stmt.setObject(2, cabinetId);
            if (stmt.executeUpdate() != 1)
            {
                throw new CabinetProvisioningException("CABINET_NOT_ELIGIBLE");
            }
        }
        return attemptId;
    }

    private void lockActiveAccount(Connection conn, UUID accountId) throws SQLException
    {
        try (PreparedStatement accountLock = conn.prepareStatement(
            "SELECT account_status FROM " + quotedPlatformSchema + ".users WHERE id = ? FOR UPDATE"))
        {
            accountLock.setObject(1, accountId);
            try (ResultSet rs = accountLock.executeQuery())
            {
                if (!rs.next() || !"ACTIVE".equals(rs.getString("account_status")))
                {
                    throw new CabinetProvisioningException("ACCOUNT_NOT_ACTIVE");
                }
            }
        }
    }

    private LockedAccount lockEligibleAccount(Connection conn, UUID accountId) throws SQLException
    {
        try (PreparedStatement accountLock = conn.prepareStatement(
            "SELECT account_status, deployment_mode, email_verified_at FROM " + quotedPlatformSchema
                + ".users WHERE id = ? FOR UPDATE"))
        {
            accountLock.setObject(1, accountId);
            try (ResultSet rs = accountLock.executeQuery())
            {
                if (!rs.next() || !"ACTIVE".equals(rs.getString("account_status")))
                {
                    throw new CabinetProvisioningException("ACCOUNT_NOT_ACTIVE");
                }
                return new LockedAccount(
                    rs.getString("deployment_mode"),
                    rs.getObject("email_verified_at") != null);
            }
        }
    }

    private LockedRegistration lockRegistrationById(Connection conn, UUID registrationId,
                                                    UUID cabinetId, UUID accountId) throws SQLException
    {
        try (PreparedStatement registrationLock = conn.prepareStatement(
            "SELECT account_id, cabinet_id FROM " + quotedPlatformSchema
                + ".initial_cabinet_registrations WHERE id = ? FOR UPDATE"))
        {
            registrationLock.setObject(1, registrationId);
            return verifyLockedRegistration(registrationLock, registrationId, cabinetId, accountId);
        }
    }

    private LockedRegistration lockRegistrationByCabinet(Connection conn, UUID cabinetId, UUID accountId)
        throws SQLException
    {
        try (PreparedStatement registrationLock = conn.prepareStatement(
            "SELECT r.id, r.account_id, r.cabinet_id FROM " + quotedPlatformSchema
                + ".initial_cabinet_registrations r WHERE r.cabinet_id = ? FOR UPDATE"))
        {
            registrationLock.setObject(1, cabinetId);
            return verifyLockedRegistration(registrationLock, null, cabinetId, accountId);
        }
    }

    private static LockedRegistration verifyLockedRegistration(
        PreparedStatement registrationLock, UUID knownRegistrationId, UUID cabinetId, UUID accountId)
        throws SQLException
    {
        try (ResultSet rs = registrationLock.executeQuery())
        {
            if (!rs.next())
            {
                throw new CabinetProvisioningException("ORIGINAL_REGISTRATION_NOT_FOUND");
            }
            UUID regId = knownRegistrationId != null ? knownRegistrationId : (UUID) rs.getObject("id");
            UUID regAccountId = (UUID) rs.getObject("account_id");
            if (!accountId.equals(regAccountId))
            {
                throw new CabinetProvisioningException("ACCOUNT_DOES_NOT_OWN_REGISTRATION");
            }
            UUID regCabinetId = (UUID) rs.getObject("cabinet_id");
            if (!cabinetId.equals(regCabinetId) || rs.next())
            {
                throw new CabinetProvisioningException("REGISTRATION_CABINET_MISMATCH");
            }
            return new LockedRegistration(regId, regAccountId, regCabinetId);
        }
    }

    private LockedCabinet lockCabinet(Connection conn, UUID cabinetId, UUID accountId, String schemaName)
        throws SQLException
    {
        try (PreparedStatement cabinetLock = conn.prepareStatement(
            "SELECT owner_id, schema_name, provisioning_status, provisioning_attempt_id FROM "
                + quotedPlatformSchema + ".cabinets WHERE id = ? FOR UPDATE"))
        {
            cabinetLock.setObject(1, cabinetId);
            try (ResultSet rs = cabinetLock.executeQuery())
            {
                if (!rs.next())
                {
                    throw new CabinetProvisioningException("CABINET_NOT_FOUND");
                }
                UUID ownerId = (UUID) rs.getObject("owner_id");
                if (!accountId.equals(ownerId))
                {
                    throw new CabinetProvisioningException("CABINET_OWNER_MISMATCH");
                }
                String cabinetSchema = rs.getString("schema_name");
                if (!schemaName.equals(cabinetSchema))
                {
                    throw new CabinetProvisioningException("CABINET_SCHEMA_MISMATCH");
                }
                return new LockedCabinet(
                    rs.getString("provisioning_status"),
                    (UUID) rs.getObject("provisioning_attempt_id"));
            }
        }
    }

    private void requireActiveMembership(Connection conn, UUID cabinetId, UUID accountId) throws SQLException
    {
        try (PreparedStatement membership = conn.prepareStatement(
            "SELECT COUNT(*) FROM " + quotedPlatformSchema
                + ".cabinet_memberships WHERE cabinet_id = ? AND user_id = ? AND status = 'ACTIVE'"))
        {
            membership.setObject(1, cabinetId);
            membership.setObject(2, accountId);
            try (ResultSet rs = membership.executeQuery())
            {
                if (!rs.next() || rs.getInt(1) != 1)
                {
                    throw new CabinetProvisioningException("MEMBERSHIP_MISSING");
                }
            }
        }
    }

    private void requireTrialSubscription(Connection conn, UUID cabinetId) throws SQLException
    {
        try (PreparedStatement subscription = conn.prepareStatement(
            "SELECT COUNT(*) FROM " + quotedPlatformSchema
                + ".cabinet_subscriptions WHERE cabinet_id = ? AND subscription_status = 'TRIAL'"))
        {
            subscription.setObject(1, cabinetId);
            try (ResultSet rs = subscription.executeQuery())
            {
                if (!rs.next() || rs.getInt(1) != 1)
                {
                    throw new CabinetProvisioningException("TRIAL_SUBSCRIPTION_MISSING");
                }
            }
        }
    }

    /**
     * Account eligibility snapshot acquired under {@code FOR UPDATE} on {@code users}.
     *
     * @param deploymentMode persisted account deployment mode
     * @param emailVerified  whether {@code email_verified_at} is non-null
     */
    record LockedAccount(String deploymentMode, boolean emailVerified)
    {
    }

    /**
     * Original registration linkage verified under {@code FOR UPDATE} on {@code initial_cabinet_registrations}.
     *
     * @param id        registration UUID
     * @param accountId owning account UUID
     * @param cabinetId permanently linked cabinet UUID
     */
    record LockedRegistration(UUID id, UUID accountId, UUID cabinetId)
    {
    }

    /**
     * Cabinet lifecycle state acquired under {@code FOR UPDATE} on {@code cabinets}.
     *
     * @param provisioningStatus current provisioning status
     * @param attemptId          currently recorded attempt UUID, or null
     */
    record LockedCabinet(String provisioningStatus, UUID attemptId)
    {
    }
}

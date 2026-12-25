package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.platform.DatabaseRoleVerifier;
import com.docukore.platform.cabinet.CabinetRegistrationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Cabinet provisioning service implementing the ADR-0005 recoverable provisioning sequence.
 * Orchestrates permanent allocation, session advisory locking, independent attempt claiming,
 * tenant schema/receipt creation, Flyway migrations, runtime grant verification, atomic
 * finalization, and independent failure recording through internal package collaborators.
 */
@Service
public class CabinetProvisioningService
{
    /** Class-local diagnostics never include provisioning identities or exception details. */
    private static final Logger LOG = LoggerFactory.getLogger(CabinetProvisioningService.class);

    /** Exact finite diagnostic vocabulary; public and persisted error sanitization remain independent. */
    private static final Set<String> SAFE_DIAGNOSTIC_CODES = Set.of(
        "PROVISIONING_DISABLED", "PROVISIONING_CONFIGURATION", "REGISTRATION_NOT_FOUND",
        "ACCOUNT_DOES_NOT_OWN_REGISTRATION", "CABINET_NOT_FOUND", "ACCOUNT_NOT_ACTIVE",
        "ORIGINAL_REGISTRATION_NOT_FOUND", "REGISTRATION_CABINET_MISMATCH", "CABINET_OWNER_MISMATCH",
        "CABINET_SCHEMA_MISMATCH", "CABINET_NOT_ACTIVE", "MEMBERSHIP_MISSING", "TRIAL_SUBSCRIPTION_MISSING",
        "ACCOUNT_NOT_ELIGIBLE", "EMAIL_VERIFICATION_REQUIRED", "CABINET_NOT_ELIGIBLE",
        "TENANT_MIGRATIONS_INCOMPLETE", "PROVISIONING_LOCK_LOST", "PROVISIONING_ATTEMPT_MISMATCH",
        "PROVISIONING_CONNECTION_FAILED", "PROVISIONING_TIMEOUT", "PROVISIONING_DATABASE_ERROR", "PROVISIONING_FAILED");

    /** Repository for permanent REQUIRES_NEW cabinet schema allocation. */
    private final CabinetRegistrationRepository registrationRepository;

    /** Provisioning capability configuration and bounds. */
    private final CabinetProvisioningProperties properties;

    /** Privileged unpooled connection factory and shared per-cabinet advisory-lock protocol. */
    private final ProvisioningLockSession lockSession;

    /** Tenant schema DDL, immutable creation receipts, and Flyway migration execution. */
    private final CabinetSchemaProvisioner schemaProvisioner;

    /** Platform-schema provisioning state transitions, row locking, failure recording, and finalization. */
    private final CabinetProvisioningLedger ledger;

    CabinetProvisioningService(
        CabinetRegistrationRepository registrationRepository,
        CabinetProvisioningProperties properties,
        ProvisioningLockSession lockSession,
        CabinetSchemaProvisioner schemaProvisioner,
        CabinetProvisioningLedger ledger)
    {
        this.registrationRepository = Objects.requireNonNull(
            registrationRepository, "Registration repository is required");
        this.properties = Objects.requireNonNull(properties, "Provisioning properties are required");
        this.lockSession = Objects.requireNonNull(lockSession, "Provisioning lock session is required");
        this.schemaProvisioner = Objects.requireNonNull(schemaProvisioner, "Schema provisioner is required");
        this.ledger = Objects.requireNonNull(ledger, "Provisioning ledger is required");
    }

    /**
     * Assembles a provisioning service with its standard internal collaborators when instantiated outside Spring.
     *
     * @param registrationRepository permanent allocation repository
     * @param properties             privileged provisioning credentials and timeouts
     * @param platformJdbc           platform JDBC template
     * @param platform               platform schema properties
     * @param deploymentProperties   deployment mode properties
     * @return assembled cabinet provisioning service
     */
    public static CabinetProvisioningService create(
        CabinetRegistrationRepository registrationRepository,
        CabinetProvisioningProperties properties,
        JdbcTemplate platformJdbc,
        PlatformProperties platform,
        DeploymentProperties deploymentProperties)
    {
        ProvisioningLockSession lockSession = new ProvisioningLockSession(properties, platform);
        CabinetSchemaProvisioner schemaProvisioner = new CabinetSchemaProvisioner(properties, platform);
        CabinetProvisioningLedger ledger = new CabinetProvisioningLedger(
            platformJdbc, platform, deploymentProperties, lockSession, schemaProvisioner, Clock.systemUTC());
        return new CabinetProvisioningService(
            registrationRepository, properties, lockSession, schemaProvisioner, ledger);
    }

    /**
     * Provision a cabinet for the given registration.
     * Uses advisory locks to ensure serialized recoverable provisioning.
     * Safe for retry on failure or IN_PROGRESS status.
     *
     * @param registrationId the original registration UUID
     * @param accountId      the account UUID (verified against registration)
     * @return provisioning result with cabinet UUID and status
     */
    public ProvisioningResult provision(UUID registrationId, UUID accountId)
    {
        String phase = "CONFIGURATION";
        LOG.debug("event=CABINET_PROVISIONING_BEGIN phase=CONFIGURATION");
        CabinetRegistrationRepository.Allocation allocation;
        try
        {
            // Step 1: Verify provisioning capability is enabled
            properties.requireEnabled();

            // Step 2: Validate account ownership against original registration before any allocation
            phase = "OWNERSHIP";
            ledger.validateAccountOwnsRegistration(registrationId, accountId);

            // Step 3: Call idempotent allocation boundary (REQUIRES_NEW transaction)
            phase = "ALLOCATION";
            allocation = registrationRepository.allocate(registrationId);
        } catch (RuntimeException failure)
        {
            LOG.warn("event=CABINET_PROVISIONING_FAILED phase={} code={}", phase, safeDiagnosticCode(failure));
            throw failure;
        }
        LOG.debug("event=CABINET_PROVISIONING_PHASE phase=ALLOCATION_RETURNED");
        UUID cabinetId = allocation.cabinetId();
        String schemaName = allocation.schemaName();
        UUID reservationId = allocation.reservationId();

        // One physical session owns the stable cabinet lock through validation or recovery.
        UUID attemptId = null;
        phase = "CONNECTION";
        try (Connection provisioningConn = lockSession.openConnection())
        {
            provisioningConn.setAutoCommit(false);

            // Acquire per-cabinet advisory lock
            phase = "LOCK";
            if (!lockSession.tryAcquireAdvisoryLock(provisioningConn, cabinetId))
            {
                LOG.debug("event=CABINET_PROVISIONING_LOCK_CONTENDED outcome=IN_PROGRESS");
                return new ProvisioningResult(cabinetId, ProvisioningStatus.IN_PROGRESS);
            }

            try
            {
                phase = "STATUS_CHECK";
                // A predecessor may have completed before this caller acquired L.
                if ("ACTIVE".equals(ledger.readCabinetStatus(provisioningConn, cabinetId)))
                {
                    phase = "COMPLETED_VALIDATION";
                    ledger.validateCompleted(provisioningConn, cabinetId, accountId, schemaName, reservationId);
                    provisioningConn.commit();
                    LOG.debug("event=CABINET_PROVISIONING_COMPLETED_REUSE outcome=ACTIVE");
                    return new ProvisioningResult(cabinetId, ProvisioningStatus.ACTIVE);
                }

                phase = "CLAIM";
                // C is unpooled and independent of both L and any ambient Spring transaction.
                attemptId = ledger.claimAttempt(provisioningConn, registrationId, cabinetId, accountId, schemaName);
                LOG.debug("event=CABINET_PROVISIONING_PHASE phase=CLAIM_COMMITTED");

                phase = "SCHEMA_RECEIPT";
                lockSession.requireAttemptOwnership(provisioningConn, cabinetId, attemptId);
                // Create or validate the immutable schema/receipt pair in the same transaction.
                schemaProvisioner.createSchemaWithReceipt(provisioningConn, cabinetId, schemaName, reservationId);
                lockSession.requireAttemptOwnership(provisioningConn, cabinetId, attemptId);
                provisioningConn.commit();
                LOG.debug("event=CABINET_PROVISIONING_PHASE phase=SCHEMA_RECEIPT_COMMITTED");

                phase = "MIGRATIONS";
                // Do not retain row locks across independently connected Flyway execution.
                lockSession.requireAttemptOwnership(provisioningConn, cabinetId, attemptId);
                provisioningConn.commit();
                schemaProvisioner.applyTenantMigrations(schemaName);
                LOG.debug("event=CABINET_PROVISIONING_PHASE phase=MIGRATIONS_RETURNED");

                phase = "RUNTIME_GRANTS";
                DatabaseRoleVerifier.verifyTenantAccess(provisioningConn, schemaName);

                phase = "ACTIVATION";
                lockSession.requireAttemptOwnership(provisioningConn, cabinetId, attemptId);
                // Finalize cabinet while holding the original advisory-lock session.
                ledger.finalizeCabinet(provisioningConn, cabinetId, accountId, schemaName, reservationId, attemptId);
                provisioningConn.commit();
                LOG.info("event=CABINET_PROVISIONING_ACTIVATED phase=ACTIVATION_COMMITTED outcome=ACTIVE");

                return new ProvisioningResult(cabinetId, ProvisioningStatus.ACTIVE);
            } catch (Exception e)
            {
                LOG.warn("event=CABINET_PROVISIONING_FAILED phase={} code={}", phase, safeDiagnosticCode(e));
                try
                {
                    provisioningConn.rollback();
                } catch (SQLException rollbackFailure)
                {
                    e.addSuppressed(rollbackFailure);
                    // An unusable L must release row locks before the independent failure transaction.
                    try
                    {
                        provisioningConn.close();
                    } catch (SQLException closeFailure)
                    {
                        e.addSuppressed(closeFailure);
                    }
                }
                if (attemptId != null)
                {
                    recordFailureSafely(cabinetId, attemptId, e);
                }
                throw new CabinetProvisioningException(sanitizeErrorCode(e));
            }
        } catch (SQLException connectionFailure)
        {
            LOG.warn("event=CABINET_PROVISIONING_FAILED phase={} code=PROVISIONING_CONNECTION_FAILED", phase);
            throw new CabinetProvisioningException("PROVISIONING_CONNECTION_FAILED");
        }
    }

    private void recordFailureSafely(UUID cabinetId, UUID attemptId, Exception cause)
    {
        try
        {
            ledger.recordFailure(cabinetId, attemptId, sanitizeErrorCode(cause));
            LOG.debug("event=CABINET_PROVISIONING_FAILURE_RECORD_COMMITTED phase=FAILURE_RECORD");
        } catch (Exception recordFailure)
        {
            // Retain the failure internally without attaching sensitive JDBC details to the public error.
            cause.addSuppressed(recordFailure);
            LOG.warn("event=CABINET_PROVISIONING_FAILURE_RECORD_FAILED phase=FAILURE_RECORD code={}",
                safeDiagnosticCode(recordFailure));
        }
    }

    /**
     * Restricts diagnostics to the finite vocabulary without changing public error sanitization.
     *
     * @param failure the internally retained failure, never included in a log
     * @return an allowlisted diagnostic code or the fixed fallback
     */
    private String safeDiagnosticCode(Exception failure)
    {
        String code = sanitizeErrorCode(failure);
        return SAFE_DIAGNOSTIC_CODES.contains(code) ? code : "PROVISIONING_FAILED";
    }

    private String sanitizeErrorCode(Exception e)
    {
        if (e instanceof CabinetProvisioningException)
        {
            return ((CabinetProvisioningException) e).code();
        }
        if (e.getMessage() != null && e.getMessage().contains("timeout"))
        {
            return "PROVISIONING_TIMEOUT";
        }
        if (e instanceof SQLException)
        {
            return "PROVISIONING_DATABASE_ERROR";
        }
        return "PROVISIONING_FAILED";
    }
}

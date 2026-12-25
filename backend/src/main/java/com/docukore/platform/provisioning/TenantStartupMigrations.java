package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.platform.DatabaseRoleVerifier;
import com.docukore.tenant.CabinetTenantSchemaMapper;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Synchronous startup attempts; platform metadata and cabinet session locks coordinate every backend instance. */
@Component
class TenantStartupMigrations
{
    /** Ordinary class-local summaries carry only fixed event, phase, outcome and failure codes. */
    private static final Logger LOG = LoggerFactory.getLogger(TenantStartupMigrations.class);
    /** Private diagnostic destination receives tenant identity, resolved schema, version context and stack traces. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("migration");
    /** Cabinet rows must be completely provisioned regardless of administrative suspension. */
    private static final String ELIGIBLE = "provisioning_status = 'ACTIVE' AND provisioned_at IS NOT NULL";

    /** Shared unpooled privileged connection factory and per-cabinet advisory-lock protocol. */
    private final ProvisioningLockSession lockSession;
    /** Shared tenant Flyway credentials and connection bounds. */
    private final CabinetProvisioningProperties properties;
    /** Validated, quoted platform namespace. */
    private final String platform;
    /** Clock for deterministic startup attempt timestamps. */
    private final Clock clock;
    /** Bounded per-cabinet advisory-lock wait window during startup. */
    private Duration lockWaitTimeout = ProvisioningLockSession.DEFAULT_STARTUP_LOCK_WAIT;
    /** Sleep interval between non-blocking startup advisory-lock probes. */
    private Duration lockRetryInterval = ProvisioningLockSession.DEFAULT_STARTUP_LOCK_RETRY_INTERVAL;
    /** Receipt/catalog-backed mapping wired to unpooled privileged startup connections (never runtime Hikari). */
    private final CabinetTenantSchemaMapper mapper;

    TenantStartupMigrations(
        ProvisioningLockSession lockSession,
        CabinetProvisioningProperties properties,
        PlatformProperties platform,
        Clock clock)
    {
        this.lockSession = Objects.requireNonNull(lockSession, "Provisioning lock session is required");
        this.properties = Objects.requireNonNull(properties, "Provisioning properties are required");
        String schema = Objects.requireNonNull(platform, "Platform properties are required").schema();
        this.platform = '"' + schema + '"';
        this.clock = Objects.requireNonNull(clock, "Clock is required");
        // Lazy unpooled adapter opens a privileged connection only during schema resolution, never at bean creation.
        this.mapper = new CabinetTenantSchemaMapper(
            new JdbcTemplate(new StartupMigrationDataSource(lockSession)), schema);
    }

    static TenantStartupMigrations withLockWaitPolicy(
        ProvisioningLockSession lockSession,
        CabinetProvisioningProperties properties,
        PlatformProperties platform,
        Clock clock,
        Duration lockWaitTimeout,
        Duration lockRetryInterval)
    {
        Objects.requireNonNull(lockWaitTimeout, "Startup lock wait timeout is required");
        Objects.requireNonNull(lockRetryInterval, "Startup lock retry interval is required");
        if (lockWaitTimeout.isNegative() || lockWaitTimeout.isZero()
            || lockRetryInterval.isNegative() || lockRetryInterval.isZero())
        {
            throw new IllegalArgumentException("Startup lock wait timeout and retry interval must be positive");
        }
        TenantStartupMigrations instance = new TenantStartupMigrations(lockSession, properties, platform, clock);
        instance.lockWaitTimeout = lockWaitTimeout;
        instance.lockRetryInterval = lockRetryInterval;
        return instance;
    }

    void migrate() throws SQLException
    {
        List<UUID> cabinets = new ArrayList<>();
        // Failure to establish the complete eligible registry is a global startup failure.
        try (Connection connection = lockSession.openStartupMigrationConnection();
             PreparedStatement query = connection.prepareStatement(
                 "SELECT id, migration_status FROM " + platform + ".cabinets WHERE " + ELIGIBLE + " ORDER BY id");
             ResultSet rows = query.executeQuery())
        {
            while (rows.next())
            {
                cabinets.add(rows.getObject("id", UUID.class));
            }
        }
        for (UUID cabinetId : cabinets)
        {
            migrate(cabinetId);
        }
    }

    private void migrate(UUID cabinetId) throws SQLException
    {
        // Same physical-session lock/key as CabinetProvisioningService; close always releases it.
        try (Connection lock = lockSession.openStartupMigrationConnection())
        {
            boolean lockAcquired;
            try
            {
                lockAcquired = lockSession.acquireStartupAdvisoryLock(
                    lock, cabinetId, lockWaitTimeout, lockRetryInterval);
            } catch (InterruptedException interrupted)
            {
                throw new IllegalStateException("Tenant startup migration interrupted while waiting for cabinet lock",
                    interrupted);
            }
            if (!lockAcquired)
            {
                recordLockWaitTimeout(lock, cabinetId);
                return;
            }
            Cabinet cabinet = readCabinet(lock, cabinetId);
            if (cabinet == null)
            {
                return;
            }
            UUID attempt = UUID.randomUUID();
            Instant startedAt = clock.instant();
            // Commit the closed state before touching tenant DDL; a failed claim aborts startup.
            claim(lock, cabinetId, attempt, startedAt);
            LOG.debug("event=TENANT_MIGRATION_STARTED phase=CLAIM outcome=MIGRATING");
            INTERNAL.debug("event=TENANT_MIGRATION_STARTED phase=CLAIM outcome=MIGRATING cabinet={} name={} "
                + "provisioningStatus={} administrativeStatus={} attempt={} startedAt={}",
                cabinetId, cabinet.name(), cabinet.provisioningStatus(), cabinet.administrativeStatus(),
                attempt, startedAt);
            var progress = new MigrationProgress();
            String phase = "SCHEMA_RESOLUTION";
            String resolvedSchema = null;
            try
            {
                String schema = mapper.resolveSchemaName(cabinetId);
                if (!schema.equals(cabinet.schema()))
                {
                    throw new IllegalStateException("Tenant schema changed during migration claim");
                }
                resolvedSchema = schema;
                phase = "TENANT_FLYWAY";
                Flyway flyway = openTenantFlyway(schema, progress);
                MigrationInfoService preInfo = flyway.info();
                if (preInfo.current() != null)
                {
                    progress.currentVersion = version(preInfo.current());
                }
                for (MigrationInfo migration : preInfo.all())
                {
                    if (migration.getVersion() != null && migration.getState().isResolved())
                    {
                        progress.latestVersion = version(migration);
                    }
                }
                TenantFlyway.validateDiscoveredInventory(preInfo);
                flyway.migrate();
                String resultingVersion = TenantFlyway.verifyCurrentAtLatest(flyway.info());
                TenantFlyway.validateAppliedHistory(lock, schema);
                phase = "RUNTIME_GRANTS";
                DatabaseRoleVerifier.verifyTenantAccess(lock, schema);
                phase = "PUBLISH_READY";
                finish(lock, cabinetId, attempt, "READY", resultingVersion);
                INTERNAL.info("event=TENANT_MIGRATION_READY phase=PUBLISH_READY outcome=READY cabinet={} name={} "
                    + "schema={} currentVersion={} resultingVersion={} attempt={} startedAt={}",
                    cabinetId, cabinet.name(), resolvedSchema, progress.currentVersion, resultingVersion,
                    attempt, startedAt);
                LOG.info("event=TENANT_MIGRATION_READY phase=PUBLISH_READY outcome=READY");
            } catch (Exception failure)
            {
                String code = classifyFailure(phase, failure);
                logFailure(cabinet, resolvedSchema, phase, code, attempt, startedAt, progress, failure);
                LOG.error("event=TENANT_MIGRATION_FAILED phase={} outcome=MIGRATION_FAILED code={}", phase, code);
                try
                {
                    finish(lock, cabinetId, attempt, "MIGRATION_FAILED", progress.currentVersion);
                } catch (Exception recordingFailure)
                {
                    // The committed MIGRATING state is fail-closed. Never overwrite another session's attempt.
                    String statusCode = classifyFailure("STATUS_RECORD", recordingFailure);
                    logStatusFailure(cabinet, resolvedSchema, statusCode, attempt, startedAt, recordingFailure);
                    LOG.error("event=TENANT_MIGRATION_STATUS_FAILED phase=STATUS_RECORD outcome=MIGRATING code={}",
                        statusCode);
                }
            }
        }
    }

    /**
     * Package-private seam allowing focused unit/integration coverage of Flyway current-version and
     * discovered-inventory completeness edge cases without modifying production tenant SQL migrations.
     *
     * @param schema   resolved trusted tenant schema name
     * @param progress callback tracking attempted scripts
     * @return configured tenant {@link Flyway} instance
     */
    Flyway openTenantFlyway(String schema, MigrationProgress progress)
    {
        return TenantFlyway.configure(properties, schema).callbacks(progress).load();
    }

    private void recordLockWaitTimeout(Connection connection, UUID cabinetId) throws SQLException
    {
        Cabinet cabinet = readCabinet(connection, cabinetId);
        if (cabinet == null)
        {
            return;
        }
        Instant observedAt = clock.instant();
        CabinetProvisioningException timeout = new CabinetProvisioningException("TENANT_MIGRATION_LOCK_TIMEOUT");
        try
        {
            INTERNAL.error("event=TENANT_MIGRATION_FAILED phase=LOCK_WAIT code=TENANT_MIGRATION_LOCK_TIMEOUT "
                + "cabinet={} name={} schema=null provisioningStatus={} administrativeStatus={} "
                + "migrationStatus={} waitMillis={} observedAt={} exceptionClass={} exceptionMessage={}",
                cabinet.id(), cabinet.name(), cabinet.provisioningStatus(), cabinet.administrativeStatus(),
                cabinet.migrationStatus(), lockWaitTimeout.toMillis(), observedAt,
                timeout.getClass().getName(), timeout.getMessage(), timeout);
        } catch (RuntimeException diagnosticFailure)
        {
            timeout.addSuppressed(diagnosticFailure);
        }
        LOG.error("event=TENANT_MIGRATION_FAILED phase=LOCK_WAIT outcome=UNAVAILABLE "
            + "code=TENANT_MIGRATION_LOCK_TIMEOUT");
    }

    private Cabinet readCabinet(Connection connection, UUID cabinetId) throws SQLException
    {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT name, schema_name, provisioning_status, administrative_status, migration_status FROM " + platform
                + ".cabinets WHERE id = ? AND " + ELIGIBLE))
        {
            query.setObject(1, cabinetId);
            try (ResultSet row = query.executeQuery())
            {
                return row.next() ? new Cabinet(cabinetId, row.getString(1), row.getString(2),
                    row.getString(3), row.getString(4), row.getString(5)) : null;
            }
        }
    }

    private void claim(Connection connection, UUID cabinetId, UUID attempt, Instant startedAt) throws SQLException
    {
        try (PreparedStatement update = connection.prepareStatement("UPDATE " + platform
            + ".cabinets SET migration_status='MIGRATING', migration_attempt_id=?, migration_started_at=?, "
            + "migration_finished_at=NULL WHERE id=? AND " + ELIGIBLE))
        {
            update.setObject(1, attempt);
            update.setTimestamp(2, java.sql.Timestamp.from(startedAt));
            update.setObject(3, cabinetId);
            if (update.executeUpdate() != 1)
            {
                throw new SQLException("Tenant migration claim could not be established");
            }
        }
    }

    private void finish(Connection connection, UUID cabinetId, UUID attempt, String state, String version)
        throws SQLException
    {
        // Publishing is conditional on both the attempt token and this exact physical session's lock ownership.
        try (PreparedStatement update = connection.prepareStatement("UPDATE " + platform
            + ".cabinets SET migration_status=?, migration_finished_at=CURRENT_TIMESTAMP, migration_version=? "
            + "WHERE id=? AND migration_attempt_id=? AND migration_status='MIGRATING' AND "
            + ProvisioningLockSession.OWNS_ADVISORY_LOCK_PREDICATE))
        {
            update.setString(1, state);
            update.setString(2, version);
            update.setObject(3, cabinetId);
            update.setObject(4, attempt);
            update.setLong(5, ProvisioningLockSession.advisoryLockClassId(cabinetId));
            update.setLong(6, ProvisioningLockSession.advisoryLockObjId(cabinetId));
            if (update.executeUpdate() != 1)
            {
                throw new SQLException("Tenant migration attempt or session lock ownership lost");
            }
        }
    }

    private static void logFailure(Cabinet cabinet, String resolvedSchema, String phase, String code, UUID attempt,
        Instant startedAt, MigrationProgress progress, Exception failure)
    {
        try
        {
            INTERNAL.error("event=TENANT_MIGRATION_FAILED phase={} code={} cabinet={} name={} schema={} "
                + "provisioningStatus={} administrativeStatus={} currentVersion={} latestVersion={} migration={} "
                + "attempt={} startedAt={} exceptionClass={} exceptionMessage={}",
                phase, code, cabinet.id(), cabinet.name(), resolvedSchema, cabinet.provisioningStatus(),
                cabinet.administrativeStatus(), progress.currentVersion, progress.latestVersion, progress.attempted,
                attempt, startedAt, failure.getClass().getName(), failure.getMessage(), failure);
        } catch (RuntimeException diagnosticFailure)
        {
            failure.addSuppressed(diagnosticFailure);
        }
    }

    private static void logStatusFailure(Cabinet cabinet, String resolvedSchema, String code, UUID attempt,
        Instant startedAt, Exception recordingFailure)
    {
        try
        {
            INTERNAL.error("event=TENANT_MIGRATION_STATUS_FAILED phase=STATUS_RECORD code={} cabinet={} name={} "
                + "schema={} attempt={} startedAt={} exceptionClass={} exceptionMessage={}",
                code, cabinet.id(), cabinet.name(), resolvedSchema, attempt, startedAt,
                recordingFailure.getClass().getName(), recordingFailure.getMessage(), recordingFailure);
        } catch (RuntimeException diagnosticFailure)
        {
            recordingFailure.addSuppressed(diagnosticFailure);
        }
    }

    private static String classifyFailure(String phase, Exception failure)
    {
        if ("SCHEMA_RESOLUTION".equals(phase) && !(failure instanceof DataAccessException))
        {
            return "TENANT_SCHEMA_IDENTITY_INVALID";
        }
        if ("TENANT_FLYWAY".equals(phase)
            && failure instanceof CabinetProvisioningException provisioning
            && "TENANT_MIGRATIONS_INCOMPLETE".equals(provisioning.code()))
        {
            return "TENANT_MIGRATIONS_INCOMPLETE";
        }
        if ("RUNTIME_GRANTS".equals(phase) && "DATABASE_TENANT_RUNTIME_GRANTS_MISSING".equals(failure.getMessage()))
        {
            return "DATABASE_TENANT_RUNTIME_GRANTS_MISSING";
        }
        if (("PUBLISH_READY".equals(phase) || "STATUS_RECORD".equals(phase))
            && "Tenant migration attempt or session lock ownership lost".equals(failure.getMessage()))
        {
            return "TENANT_MIGRATION_LOCK_LOST";
        }
        if (failure instanceof FlywayException)
        {
            return "TENANT_FLYWAY_FAILED";
        }
        if (failure instanceof SQLException || failure instanceof DataAccessException)
        {
            return "TENANT_DATABASE_ERROR";
        }
        return "TENANT_MIGRATION_ERROR";
    }

    private static String version(MigrationInfo migration)
    {
        return migration.getVersion() == null ? migration.getDescription() : migration.getVersion().toString();
    }

    /**
     * Registry snapshot taken under the stable cabinet session lock (or post-timeout observation).
     *
     * @param id                   cabinet UUID
     * @param name                 display identifier
     * @param schema               allocated namespace
     * @param provisioningStatus   actual provisioning lifecycle
     * @param administrativeStatus independent administrative availability
     * @param migrationStatus      observed migration status
     */
    private record Cabinet(
        UUID id,
        String name,
        String schema,
        String provisioningStatus,
        String administrativeStatus,
        String migrationStatus)
    {
    }

    /** Captures the exact attempted script, including a failure after earlier pending scripts succeeded. */
    static final class MigrationProgress extends BaseCallback
    {
        /** Original history version, before this attempt. */
        private String currentVersion = "UNKNOWN";
        /** Latest resolved application migration. */
        private String latestVersion = "UNKNOWN";
        /** Script being attempted, when a migration actually began. */
        private String attempted = "UNKNOWN";

        @Override
        public boolean supports(Event event, Context context)
        {
            return event == Event.BEFORE_EACH_MIGRATE;
        }

        @Override
        public void handle(Event event, Context context)
        {
            attempted = version(context.getMigrationInfo()) + ":" + context.getMigrationInfo().getScript();
        }
    }

    /** Unpooled adapter delegating directly to {@link ProvisioningLockSession#openStartupMigrationConnection()}. */
    private static final class StartupMigrationDataSource extends AbstractDataSource
    {
        /** Shared privileged startup connection factory. */
        private final ProvisioningLockSession lockSession;

        private StartupMigrationDataSource(ProvisioningLockSession lockSession)
        {
            this.lockSession = lockSession;
        }

        @Override
        public Connection getConnection() throws SQLException
        {
            return lockSession.openStartupMigrationConnection();
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException
        {
            throw new UnsupportedOperationException("Explicit startup migration credentials are fixed");
        }
    }
}

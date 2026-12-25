package com.docukore.platform.provisioning;

import com.docukore.platform.DatabaseRoleVerifier;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.tenant.CabinetTenantSchemaMapper;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Synchronous startup attempts; platform metadata and cabinet session locks coordinate every backend instance. */
final class TenantStartupMigrations
{
    /** Ordinary class-local summaries carry only fixed event, phase, outcome and failure codes. */
    private static final Logger LOG = LoggerFactory.getLogger(TenantStartupMigrations.class);
    /** Private diagnostic destination receives tenant identity, resolved schema, version context and stack traces. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("migration");
    /** Cabinet rows must be completely provisioned regardless of administrative suspension. */
    private static final String ELIGIBLE = "provisioning_status = 'ACTIVE' AND provisioned_at IS NOT NULL";
    /** Privileged, unpooled connections; never lend session locks or schema state to runtime persistence. */
    private final DriverManagerDataSource source;
    /** Shared tenant Flyway credentials and connection bounds. */
    private final CabinetProvisioningProperties properties;
    /** Validated, quoted platform namespace. */
    private final String platform;
    /** Receipt/catalog-backed mapping, also used by ordinary tenant access. */
    private final CabinetTenantSchemaMapper mapper;

    TenantStartupMigrations(CabinetProvisioningProperties properties, PlatformProperties platform)
    {
        this.properties = properties;
        this.platform = '"' + new PlatformProperties(platform.schema()).schema() + '"';
        this.source = new DriverManagerDataSource(properties.url(), properties.username(), properties.password());
        var connectionProperties = new java.util.Properties();
        connectionProperties.setProperty("connectTimeout", String.valueOf(properties.connectTimeout().toSeconds()));
        connectionProperties.setProperty("socketTimeout", String.valueOf(properties.networkTimeout().toSeconds()));
        source.setConnectionProperties(connectionProperties);
        // The privileged startup datasource is intentionally separate from runtime persistence.
        this.mapper = new CabinetTenantSchemaMapper(new JdbcTemplate(source), platform.schema());
    }

    void migrate() throws SQLException
    {
        List<UUID> cabinets = new ArrayList<>();
        // Failure to establish the complete eligible registry is a global startup failure.
        try (Connection connection = source.getConnection();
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
        try (Connection lock = source.getConnection())
        {
            try (PreparedStatement query = lock.prepareStatement("SELECT pg_catalog.pg_advisory_lock(?)"))
            {
                query.setLong(1, ProvisioningLockSession.advisoryLockKey(cabinetId));
                query.execute();
            }
            Cabinet cabinet = readCabinet(lock, cabinetId);
            if (cabinet == null)
            {
                return;
            }
            UUID attempt = UUID.randomUUID();
            Instant startedAt = Instant.now();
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
                var flyway = TenantFlyway.configure(properties, schema).callbacks(progress).load();
                var info = flyway.info();
                if (info.current() != null)
                {
                    progress.currentVersion = version(info.current());
                }
                for (MigrationInfo migration : info.all())
                {
                    if (migration.getVersion() != null && migration.getState().isResolved())
                    {
                        progress.latestVersion = version(migration);
                    }
                }
                flyway.migrate();
                String resultingVersion = version(flyway.info().current());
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

    private Cabinet readCabinet(Connection connection, UUID cabinetId) throws SQLException
    {
        try (PreparedStatement query = connection.prepareStatement(
            "SELECT name, schema_name, provisioning_status, administrative_status FROM " + platform
                + ".cabinets WHERE id = ? AND " + ELIGIBLE))
        {
            query.setObject(1, cabinetId);
            try (ResultSet row = query.executeQuery())
            {
                return row.next() ? new Cabinet(cabinetId, row.getString(1), row.getString(2),
                    row.getString(3), row.getString(4)) : null;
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
     * Registry snapshot taken under the stable cabinet session lock.
     *
     * @param id cabinet UUID
     * @param name display identifier
     * @param schema allocated namespace
     * @param provisioningStatus actual provisioning lifecycle
     * @param administrativeStatus independent administrative availability
     */
    private record Cabinet(UUID id, String name, String schema, String provisioningStatus, String administrativeStatus)
    {
    }

    /** Captures the exact attempted script, including a failure after earlier pending scripts succeeded. */
    private static final class MigrationProgress extends BaseCallback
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
}

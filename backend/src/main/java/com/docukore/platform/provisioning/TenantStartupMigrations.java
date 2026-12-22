package com.docukore.platform.provisioning;

import com.docukore.platform.DatabaseRoleVerifier;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.tenant.CabinetTenantSchemaMapper;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    /** Task-specific operational migration logging intentionally retains original failures and tenant identity. */
    private static final Logger LOG = LoggerFactory.getLogger(TenantStartupMigrations.class);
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
                query.setLong(1, cabinetId.getMostSignificantBits());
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
            var progress = new MigrationProgress();
            try
            {
                String schema = mapper.resolveSchemaName(cabinetId);
                if (!schema.equals(cabinet.schema()))
                {
                    throw new IllegalStateException("Tenant schema changed during migration claim");
                }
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
                DatabaseRoleVerifier.verifyTenantAccess(lock, schema);
                finish(lock, cabinetId, attempt, "READY", resultingVersion);
                LOG.info("event=TENANT_MIGRATION_READY cabinet={} schema={} version={} attempt={} startedAt={}",
                    cabinetId, schema, resultingVersion, attempt, startedAt);
            } catch (Exception failure)
            {
                logFailure(cabinet, attempt, startedAt, progress, failure);
                try
                {
                    finish(lock, cabinetId, attempt, "MIGRATION_FAILED", progress.currentVersion);
                } catch (Exception recordingFailure)
                {
                    // The committed MIGRATING state is fail-closed. Never overwrite another session's attempt.
                    LOG.error("event=TENANT_MIGRATION_STATUS_FAILED cabinet={} schema={} attempt={} startedAt={}",
                        cabinetId, cabinet.schema(), attempt, startedAt, recordingFailure);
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
        String ownsLock = "EXISTS (SELECT 1 FROM pg_catalog.pg_locks WHERE locktype='advisory' AND granted "
            + "AND mode='ExclusiveLock' AND pid=pg_catalog.pg_backend_pid() AND objsubid=1 "
            + "AND database=(SELECT oid FROM pg_catalog.pg_database WHERE datname=current_database()) "
            + "AND classid::bigint=? AND objid::bigint=?)";
        try (PreparedStatement update = connection.prepareStatement("UPDATE " + platform
            + ".cabinets SET migration_status=?, migration_finished_at=CURRENT_TIMESTAMP, migration_version=? "
            + "WHERE id=? AND migration_attempt_id=? AND migration_status='MIGRATING' AND " + ownsLock))
        {
            update.setString(1, state);
            update.setString(2, version);
            update.setObject(3, cabinetId);
            update.setObject(4, attempt);
            long key = cabinetId.getMostSignificantBits();
            update.setLong(5, key >>> 32);
            update.setLong(6, key & 0xffff_ffffL);
            if (update.executeUpdate() != 1)
            {
                throw new SQLException("Tenant migration attempt or session lock ownership lost");
            }
        }
    }

    private static void logFailure(Cabinet cabinet, UUID attempt, Instant startedAt,
        MigrationProgress progress, Exception failure)
    {
        LOG.error("event=TENANT_MIGRATION_FAILED cabinet={} name={} schema={} provisioningStatus={} "
            + "administrativeStatus={} currentVersion={} latestVersion={} migration={} attempt={} startedAt={} "
            + "exceptionClass={} exceptionMessage={}", cabinet.id(), cabinet.name(), cabinet.schema(),
            cabinet.provisioningStatus(), cabinet.administrativeStatus(), progress.currentVersion,
            progress.latestVersion, progress.attempted, attempt, startedAt, failure.getClass().getName(),
            failure.getMessage(), failure);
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

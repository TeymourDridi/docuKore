package com.docukore.tenant;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.docukore.platform.PlatformProperties;
import com.docukore.platform.provisioning.CabinetProvisioningProperties;
import com.docukore.platform.provisioning.DatabaseMigrationConfiguration;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.PostgresMigrationTest;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real platform startup strategy, trusted allocations and tenant Flyway histories on existing PostgreSQL. */
class TenantStartupMigrationIntegrationTest extends PostgresMigrationTest
{
    @Test
    void platformCompletesBeforeAllActiveAndSuspendedTenantsUpgradeAndRepeatedStartupIsSafe()
        throws Exception
    {
        var first = cabinet("13");
        var second = cabinet("14");
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET administrative_status='SUSPENDED' WHERE id=?",
            second.cabinetId());
        var excluded = new java.util.ArrayList<CabinetWithSchema>();
        for (String status : List.of("PENDING", "PROVISIONING", "PROVISIONING_FAILED"))
        {
            var cabinet = cabinet("13");
            jdbc.update("UPDATE " + platformSchema + ".cabinets SET provisioning_status=? WHERE id=?",
                status, cabinet.cabinetId());
            excluded.add(cabinet);
        }
        var incomplete = cabinet("13");
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET provisioned_at=NULL WHERE id=?",
            incomplete.cabinetId());
        excluded.add(incomplete);

        startup();
        assertEquals("17", version(first));
        assertEquals("17", version(second));
        assertEquals("READY", state(first));
        assertEquals("SUSPENDED", jdbc.queryForObject("SELECT administrative_status FROM " + platformSchema
            + ".cabinets WHERE id=?", String.class, second.cabinetId()));
        for (var cabinet : excluded)
        {
            assertEquals("13", version(cabinet));
            assertNotEquals("READY", state(cabinet));
        }
        var access = access();
        try (var ignored = access.open(first.cabinetId()))
        {
            assertEquals(first.schemaName(), TenantContext.getSchemaName());
        }
        assertThrows(IllegalStateException.class, () -> access.open(second.cabinetId()));
        try (var executor = Executors.newFixedThreadPool(2))
        {
            var a = executor.submit(this::startup);
            var b = executor.submit(this::startup);
            a.get(90, TimeUnit.SECONDS);
            b.get(90, TimeUnit.SECONDS);
        }
        assertEquals("READY", state(first));
        assertEquals("17", jdbc.queryForObject("SELECT migration_version FROM " + platformSchema
            + ".cabinets WHERE id=?", String.class, first.cabinetId()));
        assertEquals(17, jdbc.queryForObject("SELECT count(*) FROM " + first.schemaName()
            + ".flyway_schema_history_tenant WHERE success AND version IS NOT NULL", Integer.class));
    }

    @Test
    void failedTenantIsLoggedInFullAndClosedWhileOtherTenantUpgradesThenRetryRestoresReady()
    {
        var broken = cabinet("13");
        var healthy = cabinet("14");
        // A real, recoverable DDL conflict in an owned fictional test schema, never failed-history repair.
        jdbc.execute("CREATE VIEW " + broken.schemaName() + ".prescription_designs AS SELECT 1 AS conflict");
        Logger logger = (Logger) LoggerFactory.getLogger(
            "com.docukore.platform.provisioning.TenantStartupMigrations");
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try
        {
            assertDoesNotThrow(this::startup);
            assertEquals("MIGRATION_FAILED", state(broken));
            assertEquals("READY", state(healthy));
            assertEquals("17", version(healthy));
            assertEquals("AVAILABLE", jdbc.queryForObject("SELECT administrative_status FROM " + platformSchema
                + ".cabinets WHERE id=?", String.class, broken.cabinetId()));
            var failure = logs.list.stream().filter(e -> e.getFormattedMessage().contains("TENANT_MIGRATION_FAILED"))
                .findFirst().orElseThrow();
            String message = failure.getFormattedMessage();
            for (String expected : List.of(broken.cabinetId().toString(), broken.schemaName(), "Fictional cabinet",
                "ACTIVE", "AVAILABLE", "currentVersion=13", "latestVersion=17", "attempt=", "startedAt=",
                "migration=17"))
            {
                assertTrue(message.contains(expected), expected);
            }
            assertNotNull(failure.getThrowableProxy());
            assertTrue(failure.getThrowableProxy().getStackTraceElementProxyArray().length > 0);
            assertNotNull(failure.getThrowableProxy().getCause());
            var access = access();
            assertThrows(IllegalStateException.class, () -> access.open(broken.cabinetId()));
            try (var ignored = access.open(healthy.cabinetId()))
            {
                assertEquals(healthy.schemaName(), TenantContext.getSchemaName());
            }
            jdbc.execute("DROP VIEW " + broken.schemaName() + ".prescription_designs");
            startup();
            assertEquals("READY", state(broken));
            assertEquals("17", version(broken));
            try (var ignored = access.open(broken.cabinetId()))
            {
                assertTrue(TenantContext.isPresent());
            }
        } finally
        {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void migratingTenantAndUnreadableStatusInfrastructureFailClosed()
    {
        var cabinet = cabinet("13");
        assertThrows(IllegalStateException.class, () -> access().open(cabinet.cabinetId()));
        jdbc.execute("ALTER TABLE " + platformSchema + ".cabinets RENAME TO cabinets_unavailable");
        try
        {
            assertThrows(RuntimeException.class, this::startup);
            assertThrows(RuntimeException.class, () -> access().open(cabinet.cabinetId()));
        } finally
        {
            jdbc.execute("ALTER TABLE " + platformSchema + ".cabinets_unavailable RENAME TO cabinets");
        }
    }

    @Test
    void platformUpgradeCreatesStatusInfrastructureBeforeTenantAttempts()
    {
        platformSchema = newPlatform("14");
        var cabinet = createCabinetAtVersion(TestFixtures.createUser(jdbc, platformSchema), "13");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE "
            + "table_schema=? AND table_name='cabinets' AND column_name='migration_status'",
            Integer.class, platformSchema));
        startup();
        assertEquals("READY", state(cabinet));
        assertEquals("17", version(cabinet));
    }

    @Test
    void statusRecordingFailureIsLoggedAndLeavesTenantClosedWhileRemainingAttemptsFinish()
    {
        var broken = cabinet("13");
        var healthy = cabinet("14");
        jdbc.execute("CREATE VIEW " + broken.schemaName() + ".prescription_designs AS SELECT 1 AS conflict");
        jdbc.execute("CREATE FUNCTION " + platformSchema + ".reject_failed_state() RETURNS trigger LANGUAGE plpgsql "
            + "AS $$ BEGIN IF NEW.migration_status='MIGRATION_FAILED' THEN "
            + "RAISE EXCEPTION 'Fictional status recording failure'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER reject_failed_state BEFORE UPDATE ON " + platformSchema
            + ".cabinets FOR EACH ROW EXECUTE FUNCTION " + platformSchema + ".reject_failed_state()");
        Logger logger = (Logger) LoggerFactory.getLogger(
            "com.docukore.platform.provisioning.TenantStartupMigrations");
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try
        {
            startup();
            assertEquals("MIGRATING", state(broken));
            assertEquals("READY", state(healthy));
            assertThrows(IllegalStateException.class, () -> access().open(broken.cabinetId()));
            var recordingFailure = logs.list.stream()
                .filter(e -> e.getFormattedMessage().contains("TENANT_MIGRATION_STATUS_FAILED"))
                .findFirst().orElseThrow();
            assertTrue(recordingFailure.getFormattedMessage().contains(broken.cabinetId().toString()));
            assertTrue(recordingFailure.getFormattedMessage().contains(broken.schemaName()));
            assertNotNull(recordingFailure.getThrowableProxy());
        } finally
        {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void startupWaitsForTheSameCabinetLockUsedByProvisioning() throws Exception
    {
        var cabinet = cabinet("13");
        try (var lock = dataSource.getConnection();
             var statement = lock.prepareStatement("SELECT pg_advisory_lock(?)");
             var executor = Executors.newSingleThreadExecutor())
        {
            statement.setLong(1, cabinet.cabinetId().getMostSignificantBits());
            statement.execute();
            var future = executor.submit(this::startup);
            try
            {
                assertThrows(java.util.concurrent.TimeoutException.class, () -> future.get(1, TimeUnit.SECONDS));
                assertEquals("13", version(cabinet));
                assertThrows(IllegalStateException.class, () -> access().open(cabinet.cabinetId()));
            } finally
            {
                try (var unlock = lock.prepareStatement("SELECT pg_advisory_unlock(?)"))
                {
                    unlock.setLong(1, cabinet.cabinetId().getMostSignificantBits());
                    unlock.execute();
                }
            }
            future.get(60, TimeUnit.SECONDS);
            assertEquals("READY", state(cabinet));
            assertEquals("17", version(cabinet));
        }
    }

    @Test
    void lostSessionLockCannotPublishReadyOrOverwriteTheClaim()
    {
        var cabinet = cabinet("13");
        jdbc.execute("CREATE FUNCTION " + platformSchema + ".release_migration_lock() RETURNS trigger "
            + "LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_advisory_unlock("
            + cabinet.cabinetId().getMostSignificantBits() + "::bigint); RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER release_migration_lock BEFORE UPDATE ON " + platformSchema
            + ".cabinets FOR EACH ROW EXECUTE FUNCTION " + platformSchema + ".release_migration_lock()");
        startup();
        assertEquals("MIGRATING", state(cabinet));
        assertThrows(IllegalStateException.class, () -> access().open(cabinet.cabinetId()));
    }

    @Test
    void forgedCatalogIdentityFailsClosedWithoutChangingTheOtherTenant()
    {
        var broken = cabinet("13");
        var healthy = cabinet("14");
        jdbc.execute("ALTER SCHEMA " + broken.schemaName() + " RENAME TO " + broken.schemaName() + "_hidden");
        try
        {
            startup();
            assertEquals("MIGRATION_FAILED", state(broken));
            assertEquals("READY", state(healthy));
        } finally
        {
            jdbc.execute("ALTER SCHEMA " + broken.schemaName() + "_hidden RENAME TO " + broken.schemaName());
        }
    }

    @Test
    void runtimeCannotPublishMigrationHealth() throws Exception
    {
        var cabinet = cabinet("13");
        try (var runtime = OwnedTestDatabase.runtimeConnection();
             var update = runtime.prepareStatement("UPDATE " + platformSchema
                 + ".cabinets SET migration_status='READY' WHERE id=?"))
        {
            update.setObject(1, cabinet.cabinetId());
            var denied = assertThrows(java.sql.SQLException.class, update::executeUpdate);
            assertEquals("42501", denied.getSQLState());
        }
        assertEquals("MIGRATING", state(cabinet));
    }

    private CabinetWithSchema cabinet(String version)
    {
        var cabinet = createCabinetAtVersion(TestFixtures.createUser(jdbc, platformSchema), version);
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET migration_status='MIGRATING' WHERE id=?",
            cabinet.cabinetId());
        return cabinet;
    }

    private String version(CabinetWithSchema cabinet)
    {
        return tenantFlyway(cabinet.schemaName(), "latest").info().current().getVersion().toString();
    }

    private String state(CabinetWithSchema cabinet)
    {
        return jdbc.queryForObject("SELECT migration_status FROM " + platformSchema + ".cabinets WHERE id=?",
            String.class, cabinet.cabinetId());
    }

    private CabinetTenantAccess access()
    {
        return new CabinetTenantAccess(dataSource, new CabinetTenantSchemaMapper(dataSource, platformSchema),
            new PlatformProperties(platformSchema));
    }

    private void startup()
    {
        FlywayProperties flyway = new FlywayProperties();
        flyway.setUrl(dataSource.getJdbcUrl());
        flyway.setUser(dataSource.getUsername());
        flyway.setPassword(dataSource.getPassword());
        DataSourceProperties runtime = new DataSourceProperties();
        runtime.setUrl(dataSource.getJdbcUrl());
        runtime.setUsername(OwnedTestDatabase.runtimeUsername());
        runtime.setPassword(OwnedTestDatabase.runtimePassword());
        var provisioning = new CabinetProvisioningProperties(dataSource.getJdbcUrl(), dataSource.getUsername(),
            dataSource.getPassword(), null, null, null, null);
        // Exercise the registered strategy, not a separately invoked manual tenant migrator.
        var configuration = new DatabaseMigrationConfiguration();
        try
        {
            var method = DatabaseMigrationConfiguration.class.getDeclaredMethod("verifiedPlatformMigration",
                FlywayProperties.class, DataSourceProperties.class, CabinetProvisioningProperties.class,
                PlatformProperties.class);
            method.setAccessible(true);
            var strategy = (FlywayMigrationStrategy) method.invoke(configuration, flyway, runtime, provisioning,
                new PlatformProperties(platformSchema));
            strategy.migrate(platformFlyway(platformSchema, "latest"));
        } catch (ReflectiveOperationException failure)
        {
            throw new IllegalStateException(failure);
        }
    }
}

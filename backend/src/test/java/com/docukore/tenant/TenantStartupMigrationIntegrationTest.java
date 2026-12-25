package com.docukore.tenant;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.platform.provisioning.CabinetProvisioningProperties;
import com.docukore.platform.provisioning.DatabaseMigrationConfiguration;
import com.docukore.support.ApplicationLoggingExtension;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.PostgresMigrationTest;
import com.docukore.support.TestFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real platform startup strategy, trusted allocations and tenant Flyway histories on existing PostgreSQL. */
@ExtendWith(ApplicationLoggingExtension.class)
class TenantStartupMigrationIntegrationTest extends PostgresMigrationTest
{
    private static final int TENANT_MIGRATIONS = 12;
    private static final int INITIAL_TENANT_VERSION = 9;
    private static final String FAILED_MIGRATION =
        "10:V10__create_patient_documents_and_upload_attempts.sql";
    private static final Path DIAGNOSTIC_FILE = Path.of("target/wp2-unit-diagnostics/diagnostics.log");

    @Test
    void platformCompletesBeforeAllActiveAndSuspendedTenantsUpgradeAndRepeatedStartupIsSafe()
        throws Exception
    {
        var first = cabinet();
        var second = cabinet();
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET administrative_status='SUSPENDED' WHERE id=?",
            second.cabinetId());
        var excluded = new java.util.ArrayList<CabinetWithSchema>();
        for (String status : List.of("PENDING", "PROVISIONING", "PROVISIONING_FAILED"))
        {
            var cabinet = cabinet();
            jdbc.update("UPDATE " + platformSchema + ".cabinets SET provisioning_status=? WHERE id=?",
                status, cabinet.cabinetId());
            excluded.add(cabinet);
        }
        var incomplete = cabinet();
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET provisioned_at=NULL WHERE id=?",
            incomplete.cabinetId());
        excluded.add(incomplete);

        startup();
        assertEquals(String.valueOf(TENANT_MIGRATIONS), version(first));
        assertEquals(String.valueOf(TENANT_MIGRATIONS), version(second));
        assertEquals("READY", state(first));
        assertEquals("SUSPENDED", jdbc.queryForObject("SELECT administrative_status FROM " + platformSchema
            + ".cabinets WHERE id=?", String.class, second.cabinetId()));
        for (var cabinet : excluded)
        {
            assertEquals(String.valueOf(INITIAL_TENANT_VERSION), version(cabinet));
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
        assertEquals(String.valueOf(TENANT_MIGRATIONS), jdbc.queryForObject(
            "SELECT migration_version FROM " + platformSchema + ".cabinets WHERE id=?", String.class,
            first.cabinetId()));
        assertEquals(TENANT_MIGRATIONS, jdbc.queryForObject("SELECT count(*) FROM " + first.schemaName()
            + ".flyway_schema_history_tenant WHERE success AND version IS NOT NULL", Integer.class));
    }

    @Test
    void failedTenantIsLoggedPrivatelyAndClosedWhileOrdinaryLogsRemainRedactedAndRetryRestoresReady()
        throws Exception
    {
        var broken = cabinet();
        var healthy = cabinet();
        String brokenName = "Fictional Broken Clinic " + UUID.randomUUID();
        String healthyName = "Fictional Healthy Clinic " + UUID.randomUUID();
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET name=? WHERE id=?", brokenName, broken.cabinetId());
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET name=? WHERE id=?", healthyName, healthy.cabinetId());
        // A real, recoverable DDL conflict in an owned fictional test schema, never failed-history repair.
        jdbc.execute("CREATE VIEW " + broken.schemaName() + ".patient_documents AS SELECT 1 AS conflict");

        try (var routes = LogRouteCapture.open())
        {
            LoggerFactory.getLogger(getClass()).info("event=TENANT_MIGRATION_TEST_CONTROL");
            assertDoesNotThrow(this::startup);
            assertEquals("MIGRATION_FAILED", state(broken));
            assertEquals("READY", state(healthy));
            assertEquals(String.valueOf(TENANT_MIGRATIONS), version(healthy));
            assertEquals("AVAILABLE", jdbc.queryForObject("SELECT administrative_status FROM " + platformSchema
                + ".cabinets WHERE id=?", String.class, broken.cabinetId()));

            // Verify ordinary output has safe fixed event codes and zero private tenant or throwable leaks.
            assertTrue(routes.ordinary.list.stream()
                .anyMatch(e -> "event=TENANT_MIGRATION_TEST_CONTROL".equals(e.getFormattedMessage())));
            assertTrue(routes.ordinary.list.stream()
                .anyMatch(e -> "event=TENANT_MIGRATION_READY phase=PUBLISH_READY outcome=READY"
                    .equals(e.getFormattedMessage()) && e.getLevel() == Level.INFO));
            assertTrue(routes.ordinary.list.stream()
                .anyMatch(e -> ("event=TENANT_MIGRATION_FAILED phase=TENANT_FLYWAY outcome=MIGRATION_FAILED "
                    + "code=TENANT_FLYWAY_FAILED").equals(e.getFormattedMessage()) && e.getLevel() == Level.ERROR));
            assertFalse(routes.ordinary.list.stream()
                .anyMatch(e -> e.getFormattedMessage().contains("DATABASE_MIGRATION_STARTUP_FAILED")),
                "Isolated tenant failure must not emit duplicate platform-wide startup failure");
            routes.assertOrdinaryClean(broken.cabinetId().toString(), healthy.cabinetId().toString(),
                broken.schemaName(), healthy.schemaName(), brokenName, healthyName, FAILED_MIGRATION,
                "patient_documents", dataSource.getPassword(), OwnedTestDatabase.runtimePassword());

            // Verify private diagnostics captured both the successful upgrade and full failed tenant details.
            var readyEvent = routes.internal.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=TENANT_MIGRATION_READY ")
                    && e.getFormattedMessage().contains("cabinet=" + healthy.cabinetId()))
                .findFirst().orElseThrow();
            for (String expected : List.of("phase=PUBLISH_READY", "outcome=READY",
                "name=" + healthyName, "schema=" + healthy.schemaName(),
                "currentVersion=" + INITIAL_TENANT_VERSION, "resultingVersion=" + TENANT_MIGRATIONS))
            {
                assertTrue(readyEvent.getFormattedMessage().contains(expected), expected);
            }

            var failure = routes.internal.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=TENANT_MIGRATION_FAILED ")
                    && e.getFormattedMessage().contains("cabinet=" + broken.cabinetId()))
                .findFirst().orElseThrow();
            assertEquals("com.docukore.diagnostics.internal.migration", failure.getLoggerName());
            String message = failure.getFormattedMessage();
            for (String expected : List.of("phase=TENANT_FLYWAY", "code=TENANT_FLYWAY_FAILED",
                broken.cabinetId().toString(), broken.schemaName(), brokenName,
                "ACTIVE", "AVAILABLE", "currentVersion=" + INITIAL_TENANT_VERSION,
                "latestVersion=" + TENANT_MIGRATIONS, "attempt=", "startedAt=", "migration=" + FAILED_MIGRATION))
            {
                assertTrue(message.contains(expected), expected);
            }
            assertNotNull(failure.getThrowableProxy());
            assertTrue(failure.getThrowableProxy().getStackTraceElementProxyArray().length > 0);
            assertNotNull(failure.getThrowableProxy().getCause());
            assertFalse(routes.internal.list.stream()
                .anyMatch(e -> e.getFormattedMessage().contains("DATABASE_MIGRATION_STARTUP_FAILED")),
                "Isolated tenant failure must not emit duplicate platform-wide startup failure in private sink");

            // Verify actual DiagnosticEncoder file route wrote the detail and scrubbed credentials.
            assertTrue(Files.isRegularFile(DIAGNOSTIC_FILE));
            String fileText = Files.readString(DIAGNOSTIC_FILE, StandardCharsets.UTF_8);
            assertTrue(fileText.contains("event=TENANT_MIGRATION_FAILED phase=TENANT_FLYWAY "
                + "code=TENANT_FLYWAY_FAILED cabinet=" + broken.cabinetId()));
            assertTrue(fileText.contains(brokenName));
            assertTrue(fileText.contains(broken.schemaName()));
            assertFalse(fileText.contains(dataSource.getPassword()));
            assertFalse(fileText.contains(OwnedTestDatabase.runtimePassword()));

            var access = access();
            assertThrows(IllegalStateException.class, () -> access.open(broken.cabinetId()));
            try (var ignored = access.open(healthy.cabinetId()))
            {
                assertEquals(healthy.schemaName(), TenantContext.getSchemaName());
            }
            jdbc.execute("DROP VIEW " + broken.schemaName() + ".patient_documents");
            startup();
            assertEquals("READY", state(broken));
            assertEquals(String.valueOf(TENANT_MIGRATIONS), version(broken));
            try (var ignored = access.open(broken.cabinetId()))
            {
                assertTrue(TenantContext.isPresent());
            }
        }
    }

    @Test
    void migratingTenantAndUnreadableStatusInfrastructureFailClosedAndRecordTenantStartupStage()
    {
        var cabinet = cabinet();
        assertThrows(IllegalStateException.class, () -> access().open(cabinet.cabinetId()));
        jdbc.execute("ALTER TABLE " + platformSchema + ".cabinets RENAME TO cabinets_unavailable");
        try (var routes = LogRouteCapture.open())
        {
            IllegalStateException failure = assertThrows(IllegalStateException.class, this::startup);
            assertEquals("DATABASE_MIGRATION_STARTUP_FAILED", failure.getMessage());
            assertNull(failure.getCause());
            assertThrows(RuntimeException.class, () -> access().open(cabinet.cabinetId()));

            assertTrue(routes.internal.list.stream()
                .anyMatch(e -> e.getFormattedMessage().contains(
                    "event=DATABASE_MIGRATION_STARTUP_FAILED stage=TENANT_STARTUP code=DATABASE_STARTUP_SQL_ERROR")
                    && e.getThrowableProxy() != null));
            routes.assertOrdinaryClean("cabinets_unavailable", dataSource.getPassword(),
                OwnedTestDatabase.runtimePassword());
        } finally
        {
            jdbc.execute("ALTER TABLE " + platformSchema + ".cabinets_unavailable RENAME TO cabinets");
        }
    }

    @Test
    void statusRecordingFailureRoutesBothFailuresPrivatelyAndScrubsCredentialsWhileLeavingTenantClosed()
        throws Exception
    {
        var broken = cabinet();
        var healthy = cabinet();
        String brokenName = "Fictional Trigger Clinic " + UUID.randomUUID();
        String triggerSecret = "fictional-trigger-secret-" + UUID.randomUUID();
        jdbc.update("UPDATE " + platformSchema + ".cabinets SET name=? WHERE id=?", brokenName, broken.cabinetId());
        jdbc.execute("CREATE VIEW " + broken.schemaName() + ".patient_documents AS SELECT 1 AS conflict");
        jdbc.execute("CREATE FUNCTION " + platformSchema + ".reject_failed_state() RETURNS trigger LANGUAGE plpgsql "
            + "AS $$ BEGIN IF NEW.migration_status='MIGRATION_FAILED' THEN "
            + "RAISE EXCEPTION 'Fictional status recording failure password=" + triggerSecret + "'; "
            + "END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER reject_failed_state BEFORE UPDATE ON " + platformSchema
            + ".cabinets FOR EACH ROW EXECUTE FUNCTION " + platformSchema + ".reject_failed_state()");

        try (var routes = LogRouteCapture.open())
        {
            startup();
            assertEquals("MIGRATING", state(broken));
            assertEquals("READY", state(healthy));
            assertThrows(IllegalStateException.class, () -> access().open(broken.cabinetId()));

            assertTrue(routes.ordinary.list.stream()
                .anyMatch(e -> ("event=TENANT_MIGRATION_FAILED phase=TENANT_FLYWAY outcome=MIGRATION_FAILED "
                    + "code=TENANT_FLYWAY_FAILED").equals(e.getFormattedMessage())));
            assertTrue(routes.ordinary.list.stream()
                .anyMatch(e -> ("event=TENANT_MIGRATION_STATUS_FAILED phase=STATUS_RECORD outcome=MIGRATING "
                    + "code=TENANT_DATABASE_ERROR").equals(e.getFormattedMessage())));
            routes.assertOrdinaryClean(broken.cabinetId().toString(), healthy.cabinetId().toString(),
                broken.schemaName(), healthy.schemaName(), brokenName, "Fictional status recording failure",
                triggerSecret, dataSource.getPassword(), OwnedTestDatabase.runtimePassword());

            var migrationFailure = routes.internal.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=TENANT_MIGRATION_FAILED ")
                    && e.getFormattedMessage().contains("cabinet=" + broken.cabinetId()))
                .findFirst().orElseThrow();
            assertNotNull(migrationFailure.getThrowableProxy());

            var recordingFailure = routes.internal.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=TENANT_MIGRATION_STATUS_FAILED ")
                    && e.getFormattedMessage().contains("cabinet=" + broken.cabinetId()))
                .findFirst().orElseThrow();
            assertTrue(recordingFailure.getFormattedMessage().contains("schema=" + broken.schemaName()));
            assertTrue(recordingFailure.getFormattedMessage().contains("name=" + brokenName));
            assertNotNull(recordingFailure.getThrowableProxy());

            String fileText = Files.readString(DIAGNOSTIC_FILE, StandardCharsets.UTF_8);
            assertTrue(fileText.contains("event=TENANT_MIGRATION_STATUS_FAILED phase=STATUS_RECORD "
                + "code=TENANT_DATABASE_ERROR cabinet=" + broken.cabinetId()));
            assertTrue(fileText.contains("Fictional status recording failure"));
            assertFalse(fileText.contains(triggerSecret),
                "DiagnosticEncoder must scrub credential marker from trigger exception in diagnostics.log");
            assertTrue(fileText.contains("[credential omitted]"));
        }
    }

    @Test
    void startupWaitsForTheSameCabinetLockUsedByProvisioning() throws Exception
    {
        var cabinet = cabinet();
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
                assertEquals(String.valueOf(INITIAL_TENANT_VERSION), version(cabinet));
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
            assertEquals(String.valueOf(TENANT_MIGRATIONS), version(cabinet));
        }
    }

    @Test
    void lostSessionLockCannotPublishReadyOrOverwriteTheClaim()
    {
        var cabinet = cabinet();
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
    void forgedCatalogIdentityFailsClosedWithoutChangingTheOtherTenantAndOmitsUnresolvedSchema()
    {
        var broken = cabinet();
        var healthy = cabinet();
        jdbc.execute("ALTER SCHEMA " + broken.schemaName() + " RENAME TO " + broken.schemaName() + "_hidden");
        try (var routes = LogRouteCapture.open())
        {
            startup();
            assertEquals("MIGRATION_FAILED", state(broken));
            assertEquals("READY", state(healthy));

            var failure = routes.internal.list.stream()
                .filter(e -> e.getFormattedMessage().startsWith("event=TENANT_MIGRATION_FAILED ")
                    && e.getFormattedMessage().contains("cabinet=" + broken.cabinetId()))
                .findFirst().orElseThrow();
            assertTrue(failure.getFormattedMessage().contains("phase=SCHEMA_RESOLUTION"));
            assertTrue(failure.getFormattedMessage().contains("code=TENANT_SCHEMA_IDENTITY_INVALID"));
            assertTrue(failure.getFormattedMessage().contains("schema=null"),
                "Unverified schema must not be logged before trusted catalog resolution");
            routes.assertOrdinaryClean(broken.cabinetId().toString(), broken.schemaName(),
                healthy.cabinetId().toString(), healthy.schemaName());
        } finally
        {
            jdbc.execute("ALTER SCHEMA " + broken.schemaName() + "_hidden RENAME TO " + broken.schemaName());
        }
    }

    @Test
    void runtimeCannotPublishMigrationHealth() throws Exception
    {
        var cabinet = cabinet();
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

    private CabinetWithSchema cabinet()
    {
        var cabinet = createCabinetAtVersion(TestFixtures.createUser(jdbc, platformSchema),
            String.valueOf(INITIAL_TENANT_VERSION));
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
        var mapper = new CabinetTenantSchemaMapper(new JdbcTemplate(dataSource), platformSchema);
        return new CabinetTenantAccess(new JdbcTemplate(dataSource), mapper,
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
        } catch (java.lang.reflect.InvocationTargetException target)
        {
            if (target.getCause() instanceof RuntimeException runtimeFailure)
            {
                throw runtimeFailure;
            }
            throw new IllegalStateException(target.getCause());
        } catch (ReflectiveOperationException failure)
        {
            throw new IllegalStateException(failure);
        }
    }

    /** Captures both private diagnostic and root ordinary logger routes simultaneously. */
    private static final class LogRouteCapture implements AutoCloseable
    {
        /** Dedicated private logger hierarchy. */
        private final Logger internalLogger = (Logger) LoggerFactory.getLogger("com.docukore.diagnostics.internal");
        /** Root ordinary logger hierarchy. */
        private final Logger ordinaryLogger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        /** Captured private diagnostic events. */
        private final ListAppender<ILoggingEvent> internal = new ListAppender<>();
        /** Captured ordinary events. */
        private final ListAppender<ILoggingEvent> ordinary = new ListAppender<>();
        /** Previous private logger level. */
        private final Level previousLevel;

        private LogRouteCapture()
        {
            this.previousLevel = internalLogger.getLevel();
            internalLogger.setLevel(Level.DEBUG);
            internal.start();
            ordinary.start();
            internalLogger.addAppender(internal);
            ordinaryLogger.addAppender(ordinary);
        }

        private static LogRouteCapture open()
        {
            return new LogRouteCapture();
        }

        private void assertOrdinaryClean(String... forbiddenMarkers)
        {
            assertFalse(ordinary.list.stream()
                .anyMatch(e -> e.getLoggerName().startsWith("com.docukore.diagnostics.internal")),
                "Private diagnostics must never propagate to ordinary appenders");
            for (ILoggingEvent event : ordinary.list)
            {
                if (event.getLoggerName().startsWith("com.docukore."))
                {
                    assertNull(event.getThrowableProxy(),
                        () -> "Docukore ordinary log must not attach throwable: " + event.getLoggerName());
                }
                String text = event.getFormattedMessage();
                for (String marker : forbiddenMarkers)
                {
                    if (marker != null && !marker.isEmpty())
                    {
                        assertFalse(text.contains(marker),
                            () -> "Ordinary log leaked forbidden marker in " + event.getLoggerName());
                    }
                }
            }
        }

        @Override
        public void close()
        {
            internalLogger.detachAppender(internal);
            ordinaryLogger.detachAppender(ordinary);
            internal.stop();
            ordinary.stop();
            internalLogger.setLevel(previousLevel);
        }
    }
}

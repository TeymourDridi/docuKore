package com.docukore.platform.provisioning;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.infrastructure.diagnostics.DiagnosticEncoder;
import com.docukore.platform.DatabaseRoleVerifier;
import com.docukore.support.ApplicationLoggingExtension;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Pure startup validation, bounded connection lifecycle and five-stage diagnostic routing for startup migrations. */
@ExtendWith(ApplicationLoggingExtension.class)
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("java.sql.DriverManager")
class DatabaseMigrationConfigurationTest
{
    /** Configured private diagnostic log file populated through DiagnosticEncoder. */
    private static final Path DIAGNOSTIC_FILE = Path.of("target/wp2-unit-diagnostics/diagnostics.log");
    /** Configured migration password never permitted in either destination. */
    private static final String MIGRATION_SECRET = "synthetic-migration-secret-marker";
    /** Configured runtime password never permitted in either destination. */
    private static final String RUNTIME_SECRET = "synthetic-runtime-secret-marker";
    /** Private parent logger receiving startup migration details. */
    private final Logger internal = (Logger) LoggerFactory.getLogger("com.docukore.diagnostics.internal");
    /** Root logger observing ordinary appenders and verifying absence of private propagation. */
    private final Logger ordinary = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    /** Captured private diagnostic events. */
    private final ListAppender<ILoggingEvent> privateEvents = new ListAppender<>();
    /** Captured ordinary console/file events. */
    private final ListAppender<ILoggingEvent> ordinaryEvents = new ListAppender<>();
    /** Previous private logger level restored after each test. */
    private Level previousInternalLevel;

    @BeforeEach
    void captureLogRoutes()
    {
        previousInternalLevel = internal.getLevel();
        internal.setLevel(Level.DEBUG);
        privateEvents.start();
        ordinaryEvents.start();
        internal.addAppender(privateEvents);
        ordinary.addAppender(ordinaryEvents);
        LoggerFactory.getLogger(getClass()).warn("event=MIGRATION_CONFIG_TEST_CONTROL");
    }

    @AfterEach
    void detachLogRoutes()
    {
        try
        {
            assertTrue(ordinaryEvents.list.stream()
                .anyMatch(e -> "event=MIGRATION_CONFIG_TEST_CONTROL".equals(e.getFormattedMessage())));
            assertFalse(ordinaryEvents.list.stream()
                .anyMatch(e -> e.getLoggerName().startsWith("com.docukore.diagnostics.internal")));
        } finally
        {
            internal.detachAppender(privateEvents);
            ordinary.detachAppender(ordinaryEvents);
            privateEvents.stop();
            ordinaryEvents.stop();
            internal.setLevel(previousInternalLevel);
        }
    }

    @Test
    void explicitlySeparatedCredentialsAreAccepted()
    {
        assertDoesNotThrow(() -> validate("docukore", "docukore_migrator", "docukore_app", MIGRATION_SECRET));
        assertDoesNotThrow(() -> validate("docukore_test", "docukore_test_runner", "docukore_app", MIGRATION_SECRET));
    }

    @Test
    void missingMigrationCredentialsCannotFallbackToRuntime()
    {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> validate("docukore", null, "docukore_app", MIGRATION_SECRET));
        assertEquals("DATABASE_CREDENTIAL_CONFIGURATION_REQUIRED", failure.getMessage());
    }

    @Test
    void bootstrapAndRuntimeMigrationIdentitiesAreRejected()
    {
        for (String user : new String[] {"docukore", "docukore_app", "docukore_test_runner"})
        {
            assertEquals("DATABASE_CREDENTIAL_CONFIGURATION_INVALID", assertThrows(IllegalStateException.class,
                () -> validate("docukore", user, "docukore_app", MIGRATION_SECRET)).getMessage());
        }
        assertEquals("DATABASE_CREDENTIAL_CONFIGURATION_REQUIRED", assertThrows(IllegalStateException.class,
            () -> validate("docukore", "docukore_migrator", "docukore", MIGRATION_SECRET)).getMessage());
    }

    @Test
    void provisioningCannotUseDifferentCredentials()
    {
        FlywayProperties migrations = migrations("docukore", "docukore_migrator");
        DataSourceProperties runtime = runtime("docukore", "docukore_app");
        CabinetProvisioningProperties provisioning = new CabinetProvisioningProperties(
            migrations.getUrl(), migrations.getUser(), "different-synthetic-secret", null, null, null, null);
        assertEquals("DATABASE_CREDENTIAL_CONFIGURATION_REQUIRED", assertThrows(IllegalStateException.class,
            () -> DatabaseMigrationConfiguration.validateConfiguration(migrations, runtime, provisioning))
                .getMessage());
    }

    @Test
    void customizerAlignsPlatformFlywaySchemaDisablesCreateSchemasAndLocksClean()
    {
        FlywayProperties migrations = migrations("docukore", "docukore_migrator");
        DataSourceProperties runtime = runtime("docukore", "docukore_app");
        CabinetProvisioningProperties provisioning = new CabinetProvisioningProperties(
            migrations.getUrl(), migrations.getUser(), MIGRATION_SECRET, null, null, null, null);
        var fluent = Flyway.configure();

        new DatabaseMigrationConfiguration()
            .explicitMigrationCredentials(migrations, runtime, provisioning,
                new PlatformProperties("docukore_platform"))
            .customize(fluent);

        assertEquals("docukore_platform", fluent.getDefaultSchema());
        assertEquals(List.of("docukore_platform"), List.of(fluent.getSchemas()));
        assertFalse(fluent.isCreateSchemas());
        assertTrue(fluent.isCleanDisabled());
        assertEquals("flyway_schema_history", fluent.getTable());
    }

    @Test
    void verificationConnectionsUseBoundedSecondsPropertiesAndCloseBeforeSubsequentStages() throws Exception
    {
        Connection migrationConn = mock(Connection.class);
        Connection initialRuntimeConn = mock(Connection.class);
        Connection postMigrationRuntimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        List<Properties> capturedProps = new ArrayList<>();
        CabinetProvisioningProperties bounded = new CabinetProvisioningProperties(
            "jdbc:postgresql://localhost:5432/docukore", "docukore_migrator", MIGRATION_SECRET,
            Duration.ofSeconds(8), Duration.ofSeconds(7), Duration.ofSeconds(40), Duration.ofSeconds(65));

        try (MockedStatic<DriverManager> driver = mockBoundedDriverManager(
                capturedProps, migrationConn, initialRuntimeConn, postMigrationRuntimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            assertDoesNotThrow(() -> strategy(bounded, tenantStartup).migrate(flyway));

            assertEquals(3, capturedProps.size(), "Expected three distinct short-lived verification connections");
            assertConnectionProps(capturedProps.get(0), "docukore_migrator", MIGRATION_SECRET, "7", "65");
            assertConnectionProps(capturedProps.get(1), "docukore_app", RUNTIME_SECRET, "7", "65");
            assertConnectionProps(capturedProps.get(2), "docukore_app", RUNTIME_SECRET, "7", "65");

            InOrder order = inOrder(migrationConn, initialRuntimeConn, flyway, postMigrationRuntimeConn, tenantStartup);
            order.verify(migrationConn).close();
            order.verify(initialRuntimeConn).close();
            order.verify(flyway).migrate();
            order.verify(postMigrationRuntimeConn).close();
            order.verify(tenantStartup).migrate();

            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(initialRuntimeConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(postMigrationRuntimeConn, "public"));
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(initialRuntimeConn, "public"), never());
        }
    }

    @Test
    void openingMigrationConnectionFailureRecordsMigrationRoleStageAndDoesNotOpenRuntime() throws Exception
    {
        String secretMarker = "fictional-open-mig-secret-" + UUID.randomUUID();
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        SQLException cause = new SQLException("Connection refused password=" + secretMarker, "08001", 0);
        AtomicInteger attempts = new AtomicInteger();

        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            driver.when(() -> DriverManager.getConnection(
                eq("jdbc:postgresql://localhost:5432/docukore"), any(Properties.class)))
                .thenAnswer(inv ->
                {
                    attempts.incrementAndGet();
                    throw cause;
                });

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy(tenantStartup).migrate(flyway));

            assertGenericOutwardFailure(thrown);
            assertEquals(1, attempts.get());
            verifier.verifyNoInteractions();
            verifyNoInteractions(flyway, tenantStartup);
        }

        assertStageDiagnostics("MIGRATION_ROLE", "DATABASE_STARTUP_SQL_ERROR", cause, secretMarker);
    }

    @Test
    void migrationRoleFailureClosesConnectionStopsBeforeRuntimeRoleAndScrubsCredentials() throws Exception
    {
        String secretMarker = "fictional-migration-role-secret-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        SQLException cause = new SQLException("DATABASE_MIGRATION_ROLE_INVALID");
        cause.addSuppressed(new SQLException(
            "password=" + secretMarker + " url=jdbc:postgresql://migrator:" + secretMarker + "@db.invalid/docukore"));
        List<Properties> capturedProps = new ArrayList<>();

        try (MockedStatic<DriverManager> driver = mockBoundedDriverManager(capturedProps, migrationConn, runtimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            verifier.when(() -> DatabaseRoleVerifier.verifyMigration(migrationConn)).thenThrow(cause);

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy(tenantStartup).migrate(flyway));

            assertGenericOutwardFailure(thrown);
            assertEquals(1, capturedProps.size(), "Runtime connection must not open when migration role check fails");
            verify(migrationConn).close();
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(any()), never());
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(any(), eq("public")), never());
            verifyNoInteractions(runtimeConn, flyway, tenantStartup);
        }

        assertStageDiagnostics("MIGRATION_ROLE", "DATABASE_MIGRATION_ROLE_INVALID", cause, secretMarker);
    }

    @Test
    void openingRuntimeConnectionFailureRecordsRuntimeRoleStageAndClosesPriorMigrationConnection() throws Exception
    {
        String detailMarker = "fictional-open-runtime-detail-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        SQLException cause = new SQLException("Runtime socket timeout " + detailMarker, "08006", 0);
        AtomicInteger call = new AtomicInteger();

        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            driver.when(() -> DriverManager.getConnection(
                eq("jdbc:postgresql://localhost:5432/docukore"), any(Properties.class)))
                .thenAnswer(inv ->
                {
                    if (call.getAndIncrement() == 0)
                    {
                        return migrationConn;
                    }
                    throw cause;
                });

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy(tenantStartup).migrate(flyway));

            assertGenericOutwardFailure(thrown);
            verify(migrationConn).close();
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifyNoInteractions(flyway, tenantStartup);
        }

        assertStageDiagnostics("RUNTIME_ROLE", "DATABASE_STARTUP_SQL_ERROR", cause, detailMarker);
    }

    @Test
    void runtimeRoleFailureClosesRuntimeConnectionRecordsStagePrivatelyAndStopsBeforePlatformFlyway() throws Exception
    {
        String detailMarker = "fictional-runtime-role-detail-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        SQLException cause = new SQLException("DATABASE_RUNTIME_ROLE_INVALID");
        cause.initCause(new IllegalStateException(detailMarker));
        List<Properties> capturedProps = new ArrayList<>();

        try (MockedStatic<DriverManager> driver = mockBoundedDriverManager(capturedProps, migrationConn, runtimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            verifier.when(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn)).thenThrow(cause);

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy(tenantStartup).migrate(flyway));

            assertGenericOutwardFailure(thrown);
            assertEquals(2, capturedProps.size());
            verify(migrationConn).close();
            verify(runtimeConn).close();
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(any(), eq("public")), never());
            verifyNoInteractions(flyway, tenantStartup);
        }

        assertStageDiagnostics("RUNTIME_ROLE", "DATABASE_RUNTIME_ROLE_INVALID", cause, detailMarker);
    }

    @Test
    void platformFlywayFailureHasNoOpenVerificationConnectionsAndStopsBeforePlatformGrants() throws Exception
    {
        String detailMarker = "fictional-platform-flyway-sql-error-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Connection postMigrationRuntimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        FlywayException cause = new FlywayException("Migration V6 failed: " + detailMarker);
        when(flyway.migrate()).thenThrow(cause);
        List<Properties> capturedProps = new ArrayList<>();

        try (MockedStatic<DriverManager> driver = mockBoundedDriverManager(
                capturedProps, migrationConn, runtimeConn, postMigrationRuntimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy(tenantStartup).migrate(flyway));

            assertGenericOutwardFailure(thrown);
            assertEquals(2, capturedProps.size(),
                "Post-migration runtime connection must not open when platform Flyway fails");
            InOrder order = inOrder(migrationConn, runtimeConn, flyway);
            order.verify(migrationConn).close();
            order.verify(runtimeConn).close();
            order.verify(flyway).migrate();
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(any(), eq("public")), never());
            verifyNoInteractions(postMigrationRuntimeConn, tenantStartup);
        }

        assertStageDiagnostics("PLATFORM_FLYWAY", "PLATFORM_FLYWAY_FAILED", cause, detailMarker);
    }

    @Test
    void platformGrantsFailureClosesFreshRuntimeConnectionRecordsStagePrivatelyAndStopsBeforeTenantStartup()
        throws Exception
    {
        String detailMarker = "fictional-platform-grants-detail-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection initialRuntimeConn = mock(Connection.class);
        Connection postMigrationRuntimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        SQLException cause = new SQLException("DATABASE_PLATFORM_RUNTIME_GRANTS_MISSING");
        cause.addSuppressed(new IllegalStateException(detailMarker));
        List<Properties> capturedProps = new ArrayList<>();

        try (MockedStatic<DriverManager> driver = mockBoundedDriverManager(
                capturedProps, migrationConn, initialRuntimeConn, postMigrationRuntimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            verifier.when(() -> DatabaseRoleVerifier.verifyPlatformAccess(postMigrationRuntimeConn, "public"))
                .thenThrow(cause);

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy(tenantStartup).migrate(flyway));

            assertGenericOutwardFailure(thrown);
            assertEquals(3, capturedProps.size());
            verify(migrationConn).close();
            verify(initialRuntimeConn).close();
            verify(flyway).migrate();
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(postMigrationRuntimeConn, "public"));
            verify(postMigrationRuntimeConn).close();
            verifyNoInteractions(tenantStartup);
        }

        assertStageDiagnostics("PLATFORM_GRANTS", "DATABASE_PLATFORM_RUNTIME_GRANTS_MISSING", cause, detailMarker);
    }

    @Test
    void tenantStartupOrchestrationFailureRecordsTenantStartupStagePrivatelyAfterAllVerificationConnectionsClosed()
        throws Exception
    {
        String detailMarker = "fictional-registry-unreadable-" + UUID.randomUUID();
        String secretMarker = "fictional-tenant-conn-secret-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection initialRuntimeConn = mock(Connection.class);
        Connection postMigrationRuntimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        TenantStartupMigrations tenantStartup = mock(TenantStartupMigrations.class);
        SQLException cause = new SQLException(detailMarker + " password=" + secretMarker, "42P01", 0);
        doThrow(cause).when(tenantStartup).migrate();
        List<Properties> capturedProps = new ArrayList<>();

        try (MockedStatic<DriverManager> driver = mockBoundedDriverManager(
                capturedProps, migrationConn, initialRuntimeConn, postMigrationRuntimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy(tenantStartup).migrate(flyway));

            assertGenericOutwardFailure(thrown);
            InOrder order = inOrder(migrationConn, initialRuntimeConn, flyway, postMigrationRuntimeConn, tenantStartup);
            order.verify(migrationConn).close();
            order.verify(initialRuntimeConn).close();
            order.verify(flyway).migrate();
            order.verify(postMigrationRuntimeConn).close();
            order.verify(tenantStartup).migrate();
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(initialRuntimeConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(postMigrationRuntimeConn, "public"));
        }

        assertStageDiagnostics("TENANT_STARTUP", "DATABASE_STARTUP_SQL_ERROR", cause, secretMarker);
        String fileText = Files.readString(DIAGNOSTIC_FILE, StandardCharsets.UTF_8);
        assertTrue(fileText.contains(detailMarker), "Non-credential SQL failure detail must remain in private file");
    }

    private FlywayMigrationStrategy strategy(TenantStartupMigrations tenantStartup)
    {
        FlywayProperties flyway = migrations("docukore", "docukore_migrator");
        CabinetProvisioningProperties provisioning = new CabinetProvisioningProperties(
            flyway.getUrl(), flyway.getUser(), flyway.getPassword(), null, null, null, null);
        return strategy(provisioning, tenantStartup);
    }

    private FlywayMigrationStrategy strategy(CabinetProvisioningProperties provisioning,
                                             TenantStartupMigrations tenantStartup)
    {
        FlywayProperties flyway = migrations("docukore", "docukore_migrator");
        DataSourceProperties runtime = runtime("docukore", "docukore_app");
        return new DatabaseMigrationConfiguration().verifiedPlatformMigration(
            flyway, runtime, provisioning, new PlatformProperties("public"), tenantStartup);
    }

    private static MockedStatic<DriverManager> mockBoundedDriverManager(List<Properties> captured,
                                                                        Connection... connections)
    {
        MockedStatic<DriverManager> driver = mockStatic(DriverManager.class);
        AtomicInteger index = new AtomicInteger();
        driver.when(() -> DriverManager.getConnection(
            eq("jdbc:postgresql://localhost:5432/docukore"), any(Properties.class)))
            .thenAnswer(invocation ->
            {
                Properties copy = new Properties();
                copy.putAll(invocation.getArgument(1));
                captured.add(copy);
                int current = index.getAndIncrement();
                if (current >= connections.length)
                {
                    throw new AssertionError("Unexpected extra DriverManager.getConnection call #" + (current + 1));
                }
                return connections[current];
            });
        return driver;
    }

    private static void assertConnectionProps(Properties props, String expectedUser, String expectedPassword,
                                              String expectedConnectSeconds, String expectedSocketSeconds)
    {
        assertEquals(expectedUser, props.getProperty("user"));
        assertEquals(expectedPassword, props.getProperty("password"));
        assertEquals(expectedConnectSeconds, props.getProperty("connectTimeout"));
        assertEquals(expectedSocketSeconds, props.getProperty("socketTimeout"));
    }

    private static void assertGenericOutwardFailure(IllegalStateException thrown)
    {
        assertEquals("DATABASE_MIGRATION_STARTUP_FAILED", thrown.getMessage());
        assertNull(thrown.getCause(), "Outward startup exception must not carry sensitive cause");
        assertEquals(0, thrown.getSuppressed().length);
    }

    private void assertStageDiagnostics(String expectedStage, String expectedCode, Exception originalCause,
        String forbiddenOrdinaryOrSecretMarker) throws Exception
    {
        var privateMatches = privateEvents.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("event=DATABASE_MIGRATION_STARTUP_FAILED "))
            .toList();
        assertEquals(1, privateMatches.size(), "Expected exactly one private startup failure event");
        ILoggingEvent privateEvent = privateMatches.getFirst();
        assertEquals(Level.ERROR, privateEvent.getLevel());
        assertEquals("com.docukore.diagnostics.internal.migration", privateEvent.getLoggerName());
        assertTrue(privateEvent.getFormattedMessage().contains("stage=" + expectedStage));
        assertTrue(privateEvent.getFormattedMessage().contains("code=" + expectedCode));
        assertTrue(privateEvent.getFormattedMessage().contains("exceptionClass=" + originalCause.getClass().getName()));
        assertNotNull(privateEvent.getThrowableProxy());
        assertEquals(originalCause.getClass().getName(), privateEvent.getThrowableProxy().getClassName());
        assertTrue(privateEvent.getThrowableProxy().getStackTraceElementProxyArray().length > 0);

        var ordinaryMatches = ordinaryEvents.list.stream()
            .filter(e -> e.getLoggerName().equals(DatabaseMigrationConfiguration.class.getName()))
            .toList();
        assertEquals(1, ordinaryMatches.size(), "Expected one safe ordinary summary event");
        ILoggingEvent ordinaryEvent = ordinaryMatches.getFirst();
        assertEquals(Level.ERROR, ordinaryEvent.getLevel());
        assertEquals("event=DATABASE_MIGRATION_STARTUP_FAILED stage=" + expectedStage + " outcome=FAILED code="
            + expectedCode, ordinaryEvent.getFormattedMessage());
        assertNull(ordinaryEvent.getThrowableProxy(), "Ordinary logs must never carry throwables");

        for (ILoggingEvent event : ordinaryEvents.list)
        {
            assertNull(event.getThrowableProxy());
            String formatted = event.getFormattedMessage();
            assertFalse(formatted.contains(MIGRATION_SECRET));
            assertFalse(formatted.contains(RUNTIME_SECRET));
            assertFalse(formatted.contains("jdbc:postgresql://"));
            assertFalse(formatted.contains(forbiddenOrdinaryOrSecretMarker));
        }

        // Verify the real DiagnosticEncoder output on disk scrubs credentials while keeping stack traces.
        assertTrue(Files.isRegularFile(DIAGNOSTIC_FILE), "DiagnosticFileAppender must write diagnostics.log");
        String encodedFile = Files.readString(DIAGNOSTIC_FILE, StandardCharsets.UTF_8);
        assertTrue(encodedFile.contains("event=DATABASE_MIGRATION_STARTUP_FAILED stage=" + expectedStage
            + " code=" + expectedCode));
        assertTrue(encodedFile.contains(originalCause.getClass().getName()));
        assertFalse(encodedFile.contains(MIGRATION_SECRET));
        assertFalse(encodedFile.contains(RUNTIME_SECRET));

        var layout = new ch.qos.logback.classic.PatternLayout();
        layout.setContext(internal.getLoggerContext());
        layout.setPattern("%msg%n%ex{full}");
        layout.start();
        String scrubbed = DiagnosticEncoder.withoutCredentials(layout.doLayout(privateEvent));
        assertTrue(scrubbed.contains("stage=" + expectedStage));
        if (forbiddenOrdinaryOrSecretMarker.contains("-secret-"))
        {
            assertFalse(scrubbed.contains(forbiddenOrdinaryOrSecretMarker),
                "DiagnosticEncoder must scrub credential markers from message and suppressed exceptions");
            assertFalse(encodedFile.contains(forbiddenOrdinaryOrSecretMarker),
                "Encoded diagnostics.log must not contain credential markers");
            assertTrue(scrubbed.contains("[credential omitted]"));
        }
    }

    private void validate(String database, String migrationUser, String runtimeUser, String password)
    {
        FlywayProperties migrations = migrations(database, migrationUser);
        DatabaseMigrationConfiguration.validateConfiguration(migrations, runtime(database, runtimeUser),
            new CabinetProvisioningProperties(migrations.getUrl(), migrationUser, password, null, null, null, null));
    }

    private FlywayProperties migrations(String database, String username)
    {
        FlywayProperties properties = new FlywayProperties();
        properties.setUrl("jdbc:postgresql://localhost:5432/" + database);
        properties.setUser(username);
        properties.setPassword(MIGRATION_SECRET);
        return properties;
    }

    private DataSourceProperties runtime(String database, String username)
    {
        DataSourceProperties properties = new DataSourceProperties();
        properties.setUrl("jdbc:postgresql://localhost:5432/" + database);
        properties.setUsername(username);
        properties.setPassword(RUNTIME_SECRET);
        return properties;
    }
}

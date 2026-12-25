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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Pure startup validation and five-stage diagnostic routing for platform and tenant migration startup. */
@ExtendWith(ApplicationLoggingExtension.class)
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
    void migrationRoleFailureRecordsStagePrivatelyStopsBeforeRuntimeRoleAndScrubsCredentials() throws Exception
    {
        String secretMarker = "fictional-migration-role-secret-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        SQLException cause = new SQLException("DATABASE_MIGRATION_ROLE_INVALID");
        cause.addSuppressed(new SQLException(
            "password=" + secretMarker + " url=jdbc:postgresql://migrator:" + secretMarker + "@db.invalid/docukore"));

        try (MockedStatic<DriverManager> driver = mockDriverManager(migrationConn, runtimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            verifier.when(() -> DatabaseRoleVerifier.verifyMigration(migrationConn)).thenThrow(cause);

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy().migrate(flyway));

            assertGenericOutwardFailure(thrown);
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn), never());
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(runtimeConn, "public"), never());
            verifyNoInteractions(flyway);
        }

        assertStageDiagnostics("MIGRATION_ROLE", "DATABASE_MIGRATION_ROLE_INVALID", cause, secretMarker);
    }

    @Test
    void runtimeRoleFailureRecordsStagePrivatelyAndStopsBeforePlatformFlyway() throws Exception
    {
        String detailMarker = "fictional-runtime-role-detail-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        SQLException cause = new SQLException("DATABASE_RUNTIME_ROLE_INVALID");
        cause.initCause(new IllegalStateException(detailMarker));

        try (MockedStatic<DriverManager> driver = mockDriverManager(migrationConn, runtimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            verifier.when(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn)).thenThrow(cause);

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy().migrate(flyway));

            assertGenericOutwardFailure(thrown);
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(runtimeConn, "public"), never());
            verifyNoInteractions(flyway);
        }

        assertStageDiagnostics("RUNTIME_ROLE", "DATABASE_RUNTIME_ROLE_INVALID", cause, detailMarker);
    }

    @Test
    void platformFlywayFailureRecordsStagePrivatelyAndStopsBeforePlatformGrants() throws Exception
    {
        String detailMarker = "fictional-platform-flyway-sql-error-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        FlywayException cause = new FlywayException("Migration V6 failed: " + detailMarker);
        when(flyway.migrate()).thenThrow(cause);

        try (MockedStatic<DriverManager> driver = mockDriverManager(migrationConn, runtimeConn);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy().migrate(flyway));

            assertGenericOutwardFailure(thrown);
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn));
            verify(flyway).migrate();
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(runtimeConn, "public"), never());
        }

        assertStageDiagnostics("PLATFORM_FLYWAY", "PLATFORM_FLYWAY_FAILED", cause, detailMarker);
    }

    @Test
    void platformGrantsFailureRecordsStagePrivatelyAndStopsBeforeTenantStartup() throws Exception
    {
        String detailMarker = "fictional-platform-grants-detail-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Connection unexpectedTenantConn = mock(Connection.class);
        Flyway flyway = mock(Flyway.class);
        SQLException cause = new SQLException("DATABASE_PLATFORM_RUNTIME_GRANTS_MISSING");
        cause.addSuppressed(new IllegalStateException(detailMarker));

        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            driver.when(() -> DriverManager.getConnection(
                "jdbc:postgresql://localhost:5432/docukore", "docukore_migrator", MIGRATION_SECRET))
                .thenReturn(migrationConn);
            driver.when(() -> DriverManager.getConnection(
                "jdbc:postgresql://localhost:5432/docukore", "docukore_app", RUNTIME_SECRET))
                .thenReturn(runtimeConn);
            driver.when(() -> DriverManager.getConnection(
                org.mockito.ArgumentMatchers.eq("jdbc:postgresql://localhost:5432/docukore"),
                org.mockito.ArgumentMatchers.any(java.util.Properties.class)))
                .thenReturn(unexpectedTenantConn);
            verifier.when(() -> DatabaseRoleVerifier.verifyPlatformAccess(runtimeConn, "public")).thenThrow(cause);

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy().migrate(flyway));

            assertGenericOutwardFailure(thrown);
            verify(flyway).migrate();
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(runtimeConn, "public"));
            verifyNoInteractions(unexpectedTenantConn);
        }

        assertStageDiagnostics("PLATFORM_GRANTS", "DATABASE_PLATFORM_RUNTIME_GRANTS_MISSING", cause, detailMarker);
    }

    @Test
    void tenantStartupOrchestrationFailureRecordsTenantStartupStagePrivately() throws Exception
    {
        String detailMarker = "fictional-registry-unreadable-" + UUID.randomUUID();
        String secretMarker = "fictional-tenant-conn-secret-" + UUID.randomUUID();
        Connection migrationConn = mock(Connection.class);
        Connection runtimeConn = mock(Connection.class);
        Connection tenantRegistryConn = mock(Connection.class);
        PreparedStatement registryQuery = mock(PreparedStatement.class);
        Flyway flyway = mock(Flyway.class);
        SQLException cause = new SQLException(detailMarker + " password=" + secretMarker, "42P01", 0);
        when(tenantRegistryConn.prepareStatement(anyString())).thenReturn(registryQuery);
        when(registryQuery.executeQuery()).thenThrow(cause);

        try (MockedStatic<DriverManager> driver = mockStatic(DriverManager.class);
             MockedStatic<DatabaseRoleVerifier> verifier = mockStatic(DatabaseRoleVerifier.class))
        {
            driver.when(() -> DriverManager.getConnection(
                "jdbc:postgresql://localhost:5432/docukore", "docukore_migrator", MIGRATION_SECRET))
                .thenReturn(migrationConn);
            driver.when(() -> DriverManager.getConnection(
                "jdbc:postgresql://localhost:5432/docukore", "docukore_app", RUNTIME_SECRET))
                .thenReturn(runtimeConn);
            driver.when(() -> DriverManager.getConnection(
                org.mockito.ArgumentMatchers.eq("jdbc:postgresql://localhost:5432/docukore"),
                org.mockito.ArgumentMatchers.any(java.util.Properties.class)))
                .thenReturn(tenantRegistryConn);

            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> strategy().migrate(flyway));

            assertGenericOutwardFailure(thrown);
            verifier.verify(() -> DatabaseRoleVerifier.verifyMigration(migrationConn));
            verifier.verify(() -> DatabaseRoleVerifier.verifyRuntime(runtimeConn));
            verify(flyway).migrate();
            verifier.verify(() -> DatabaseRoleVerifier.verifyPlatformAccess(runtimeConn, "public"));
            verify(registryQuery).executeQuery();
        }

        assertStageDiagnostics("TENANT_STARTUP", "DATABASE_STARTUP_SQL_ERROR", cause, secretMarker);
        String fileText = Files.readString(DIAGNOSTIC_FILE, StandardCharsets.UTF_8);
        assertTrue(fileText.contains(detailMarker), "Non-credential SQL failure detail must remain in private file");
    }

    private FlywayMigrationStrategy strategy()
    {
        FlywayProperties flyway = migrations("docukore", "docukore_migrator");
        DataSourceProperties runtime = runtime("docukore", "docukore_app");
        CabinetProvisioningProperties provisioning = new CabinetProvisioningProperties(
            flyway.getUrl(), flyway.getUser(), flyway.getPassword(), null, null, null, null);
        return new DatabaseMigrationConfiguration().verifiedPlatformMigration(
            flyway, runtime, provisioning, new PlatformProperties("public"));
    }

    private MockedStatic<DriverManager> mockDriverManager(Connection migrationConn, Connection runtimeConn)
    {
        MockedStatic<DriverManager> driver = mockStatic(DriverManager.class);
        driver.when(() -> DriverManager.getConnection(
            "jdbc:postgresql://localhost:5432/docukore", "docukore_migrator", MIGRATION_SECRET))
            .thenReturn(migrationConn);
        driver.when(() -> DriverManager.getConnection(
            "jdbc:postgresql://localhost:5432/docukore", "docukore_app", RUNTIME_SECRET))
            .thenReturn(runtimeConn);
        return driver;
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

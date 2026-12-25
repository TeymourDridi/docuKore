package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.platform.DatabaseRoleVerifier;
import org.flywaydb.core.api.FlywayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Properties;

/** Explicit migration credentials are validated before Flyway can adopt runtime datasource defaults. */
@Configuration(proxyBeanMethods = false)
class DatabaseMigrationConfiguration
{
    /** Ordinary class-local summaries never include connection configuration, SQL, credentials or throwables. */
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseMigrationConfiguration.class);
    /** Dedicated private diagnostic channel preserves original startup migration failures and stacks. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("migration");

    @Bean
    FlywayConfigurationCustomizer explicitMigrationCredentials(FlywayProperties flyway,
            DataSourceProperties runtime, CabinetProvisioningProperties provisioning,
            PlatformProperties platform)
    {
        validateConfiguration(flyway, runtime, provisioning);
        Objects.requireNonNull(platform, "Platform properties are required");
        String schema = platform.schema();
        return configuration -> configuration
            .schemas(schema)
            .defaultSchema(schema)
            .createSchemas(false)
            .cleanDisabled(true);
    }

    @Bean
    FlywayMigrationStrategy verifiedPlatformMigration(FlywayProperties flyway, DataSourceProperties runtime,
            CabinetProvisioningProperties provisioning, PlatformProperties platform,
            TenantStartupMigrations tenantStartupMigrations)
    {
        validateConfiguration(flyway, runtime, provisioning);
        Objects.requireNonNull(platform, "Platform properties are required");
        Objects.requireNonNull(tenantStartupMigrations, "Tenant startup migrations are required");
        return migrations ->
        {
            String stage = "MIGRATION_ROLE";
            try
            {
                stage = "MIGRATION_ROLE";
                try (Connection migration = openBoundedConnection(
                    flyway.getUrl(), flyway.getUser(), flyway.getPassword(), provisioning))
                {
                    DatabaseRoleVerifier.verifyMigration(migration);
                }

                stage = "RUNTIME_ROLE";
                try (Connection application = openBoundedConnection(
                    runtime.getUrl(), runtime.getUsername(), runtime.getPassword(), provisioning))
                {
                    DatabaseRoleVerifier.verifyRuntime(application);
                }

                stage = "PLATFORM_FLYWAY";
                migrations.migrate();

                stage = "PLATFORM_GRANTS";
                try (Connection postMigrationRuntime = openBoundedConnection(
                    runtime.getUrl(), runtime.getUsername(), runtime.getPassword(), provisioning))
                {
                    DatabaseRoleVerifier.verifyPlatformAccess(postMigrationRuntime, platform.schema());
                }

                stage = "TENANT_STARTUP";
                // The initializer cannot finish (or publish application readiness) until every tenant attempt ends.
                tenantStartupMigrations.migrate();
            } catch (SQLException | RuntimeException failure)
            {
                recordStartupFailure(stage, failure);
                // Never propagate connection configuration, SQL, credentials or provider error text.
                throw new IllegalStateException("DATABASE_MIGRATION_STARTUP_FAILED");
            }
        };
    }

    private static Connection openBoundedConnection(String url, String username, String password,
            CabinetProvisioningProperties bounds) throws SQLException
    {
        Properties driverProperties = new Properties();
        driverProperties.setProperty("user", username);
        driverProperties.setProperty("password", password);
        driverProperties.setProperty("connectTimeout", String.valueOf(bounds.connectTimeout().toSeconds()));
        driverProperties.setProperty("socketTimeout", String.valueOf(bounds.networkTimeout().toSeconds()));
        return DriverManager.getConnection(url, driverProperties);
    }

    private static void recordStartupFailure(String stage, Exception failure)
    {
        String code = classifyStartupFailure(stage, failure);
        try
        {
            INTERNAL.error("event=DATABASE_MIGRATION_STARTUP_FAILED stage={} code={} exceptionClass={} "
                + "exceptionMessage={}", stage, code, failure.getClass().getName(), failure.getMessage(), failure);
        } catch (RuntimeException diagnosticFailure)
        {
            // Never mask the original startup failure if private diagnostic delivery fails.
            failure.addSuppressed(diagnosticFailure);
        }
        try
        {
            LOG.error("event=DATABASE_MIGRATION_STARTUP_FAILED stage={} outcome=FAILED code={}", stage, code);
        } catch (RuntimeException diagnosticFailure)
        {
            failure.addSuppressed(diagnosticFailure);
        }
    }

    private static String classifyStartupFailure(String stage, Exception failure)
    {
        if ("MIGRATION_ROLE".equals(stage) && "DATABASE_MIGRATION_ROLE_INVALID".equals(failure.getMessage()))
        {
            return "DATABASE_MIGRATION_ROLE_INVALID";
        }
        if ("RUNTIME_ROLE".equals(stage) && "DATABASE_RUNTIME_ROLE_INVALID".equals(failure.getMessage()))
        {
            return "DATABASE_RUNTIME_ROLE_INVALID";
        }
        if ("PLATFORM_GRANTS".equals(stage)
            && "DATABASE_PLATFORM_RUNTIME_GRANTS_MISSING".equals(failure.getMessage()))
        {
            return "DATABASE_PLATFORM_RUNTIME_GRANTS_MISSING";
        }
        if ("PLATFORM_FLYWAY".equals(stage) && failure instanceof FlywayException)
        {
            return "PLATFORM_FLYWAY_FAILED";
        }
        if (failure instanceof SQLException)
        {
            return "DATABASE_STARTUP_SQL_ERROR";
        }
        return "DATABASE_MIGRATION_STARTUP_FAILED";
    }

    /**
     * Pure validation also supports focused tests without any database connection.
     *
     * @param flyway explicit platform migration configuration
     * @param runtime application datasource configuration
     * @param provisioning dedicated tenant migration configuration
     */
    static void validateConfiguration(FlywayProperties flyway, DataSourceProperties runtime,
                                      CabinetProvisioningProperties provisioning)
    {
        if (!flyway.isEnabled() || blank(flyway.getUrl()) || blank(flyway.getUser()) || blank(flyway.getPassword())
            || blank(runtime.getUrl()) || blank(runtime.getPassword())
            || !DatabaseRoleVerifier.RUNTIME_ROLE.equals(runtime.getUsername())
            || !Objects.equals(runtime.getUrl(), flyway.getUrl())
            || !Objects.equals(flyway.getUrl(), provisioning.url())
            || !Objects.equals(flyway.getUser(), provisioning.username())
            || !Objects.equals(flyway.getPassword(), provisioning.password()))
        {
            throw new IllegalStateException("DATABASE_CREDENTIAL_CONFIGURATION_REQUIRED");
        }
        try
        {
            URI uri = URI.create(flyway.getUrl().replaceFirst("^jdbc:", ""));
            String expectedRole = "/docukore_test".equals(uri.getPath())
                ? "docukore_test_runner" : "docukore_migrator";
            if (!flyway.getUrl().startsWith("jdbc:postgresql://") || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getFragment() != null || !expectedRole.equals(flyway.getUser())
                || !("/docukore".equals(uri.getPath()) || "/docukore_test".equals(uri.getPath())))
            {
                throw new IllegalArgumentException();
            }
            provisioning.requireEnabled();
        } catch (RuntimeException failure)
        {
            throw new IllegalStateException("DATABASE_CREDENTIAL_CONFIGURATION_INVALID");
        }
    }

    private static boolean blank(String value)
    {
        return value == null || value.isBlank();
    }
}

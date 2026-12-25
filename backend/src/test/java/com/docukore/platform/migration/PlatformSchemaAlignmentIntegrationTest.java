package com.docukore.platform.migration;

import com.docukore.DocukoreApplication;
import com.docukore.identity.AccountRepository;
import com.docukore.infrastructure.configuration.ApplicationEnvironment;
import com.docukore.infrastructure.configuration.PlatformProperties;
import com.docukore.support.OwnedTestDatabase;
import com.docukore.support.SharedPostgresTest;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies real Spring Boot + Flyway + Hikari + PostgreSQL alignment for a custom platform schema
 * ({@code docukore_platform}) and default {@code public} property resolution without test-only schema overrides.
 */
class PlatformSchemaAlignmentIntegrationTest extends SharedPostgresTest
{
    /** Custom platform schema name exercised end-to-end against real PostgreSQL. */
    private static final String CUSTOM_SCHEMA = "docukore_platform";

    @Override
    protected boolean migratePlatformAtStart()
    {
        return false;
    }

    @Test
    void customPlatformSchemaMigratesAndConfiguresRuntimePoolUsingSinglePropertySourceOfTruth() throws Exception
    {
        createOwnedSchema(CUSTOM_SCHEMA);
        try (Connection migrator = OwnedTestDatabase.connection();
             Statement statement = migrator.createStatement())
        {
            statement.execute("REVOKE ALL ON SCHEMA \"" + CUSTOM_SCHEMA + "\" FROM PUBLIC");
            statement.execute("REVOKE CREATE ON SCHEMA \"" + CUSTOM_SCHEMA + "\" FROM docukore_app");
            statement.execute("GRANT USAGE ON SCHEMA \"" + CUSTOM_SCHEMA + "\" TO docukore_app");
        }

        // Supply ONLY docukore.platform.schema — no spring.flyway.schemas, spring.flyway.default-schema,
        // spring.datasource.hikari.schema or spring.session.jdbc.table-name overrides.
        try (ConfigurableApplicationContext context = startApplication(CUSTOM_SCHEMA))
        {
            PlatformProperties platform = context.getBean(PlatformProperties.class);
            assertEquals(CUSTOM_SCHEMA, platform.schema());

            Flyway flyway = context.getBean(Flyway.class);
            assertEquals(CUSTOM_SCHEMA, flyway.getConfiguration().getDefaultSchema());
            assertEquals(List.of(CUSTOM_SCHEMA), List.of(flyway.getConfiguration().getSchemas()));
            assertFalse(flyway.getConfiguration().isCreateSchemas());
            assertEquals("flyway_schema_history", flyway.getConfiguration().getTable());

            HikariDataSource runtimePool = context.getBean(HikariDataSource.class);
            assertEquals(CUSTOM_SCHEMA, runtimePool.getSchema());

            try (Connection runtime = runtimePool.getConnection())
            {
                assertEquals(CUSTOM_SCHEMA, runtime.getSchema());
                assertEquals(CUSTOM_SCHEMA, queryString(runtime, "SELECT current_schema()"));
                assertTrue(queryBoolean(runtime,
                    "SELECT pg_catalog.has_schema_privilege(current_user, ?, 'USAGE')", CUSTOM_SCHEMA));
                assertFalse(queryBoolean(runtime,
                    "SELECT pg_catalog.has_schema_privilege(current_user, ?, 'CREATE')", CUSTOM_SCHEMA));

                // Verify platform runtime restrictions: DDL and flyway history access remain denied.
                runtime.setAutoCommit(false);
                try
                {
                    assertSqlDenied(runtime,
                        "CREATE TABLE \"" + CUSTOM_SCHEMA + "\".runtime_denied_probe (id integer)");
                    assertSqlDenied(runtime,
                        "SELECT count(*) FROM \"" + CUSTOM_SCHEMA + "\".flyway_schema_history");
                    assertSqlDenied(runtime,
                        "DELETE FROM \"" + CUSTOM_SCHEMA + "\".cabinet_schema_allocations WHERE false");
                } finally
                {
                    runtime.rollback();
                }
            }

            // Verify Flyway history and platform tables exist in docukore_platform (migrated by production wiring).
            try (Connection migrator = OwnedTestDatabase.connection())
            {
                assertEquals(6L, queryLong(migrator,
                    "SELECT count(*) FROM \"" + CUSTOM_SCHEMA + "\".flyway_schema_history WHERE success"));
                assertEquals(6L, queryLong(migrator,
                    "SELECT max(version::integer) FROM \"" + CUSTOM_SCHEMA
                        + "\".flyway_schema_history WHERE success"));
                assertTrue(queryBoolean(migrator,
                    "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_tables "
                        + "WHERE schemaname = ? AND tablename = 'spring_session')", CUSTOM_SCHEMA));

                // Verify default privileges target docukore_platform: future migrator table gets DML only.
                try (Statement ddl = migrator.createStatement())
                {
                    ddl.execute("CREATE TABLE \"" + CUSTOM_SCHEMA
                        + "\".future_default_priv_probe (id integer PRIMARY KEY)");
                }
            }

            try (Connection runtime = runtimePool.getConnection())
            {
                assertTrue(queryBoolean(runtime,
                    "SELECT pg_catalog.has_table_privilege(current_user, ?, 'SELECT')",
                    "\"" + CUSTOM_SCHEMA + "\".future_default_priv_probe"));
                assertTrue(queryBoolean(runtime,
                    "SELECT pg_catalog.has_table_privilege(current_user, ?, 'INSERT')",
                    "\"" + CUSTOM_SCHEMA + "\".future_default_priv_probe"));
                assertFalse(queryBoolean(runtime,
                    "SELECT pg_catalog.has_table_privilege(current_user, ?, 'TRUNCATE')",
                    "\"" + CUSTOM_SCHEMA + "\".future_default_priv_probe"));
            }

            // Verify platform repository queries target docukore_platform.
            AccountRepository accounts = context.getBean(AccountRepository.class);
            assertTrue(accounts.setupAvailable());
            accounts.createFirstOwner("custom_schema_doctor", "Dr. Custom Schema", "fictional-hash");
            assertTrue(accounts.find("custom_schema_doctor").isPresent());
            assertFalse(accounts.setupAvailable());

            // Verify Spring Session table name resolved to docukore_platform.spring_session.
            assertEquals(CUSTOM_SCHEMA + ".spring_session",
                context.getEnvironment().getProperty("spring.session.jdbc.table-name"));

            // Verify platform queries used docukore_platform, not another schema.
            JdbcTemplate runtimeJdbc = context.getBean(JdbcTemplate.class);
            assertEquals(1, runtimeJdbc.queryForObject(
                "SELECT count(*) FROM \"" + CUSTOM_SCHEMA + "\".users WHERE username_normalized = ?",
                Integer.class, "custom_schema_doctor"));
        }
    }

    @Test
    void omittedPlatformSchemaResolvesApplicationYamlPropertiesToPublicDefaults() throws Exception
    {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        List<PropertySource<?>> loaded = new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));
        environment.getPropertySources().addLast(loaded.getFirst());

        assertEquals("public", new PlatformProperties(environment.getProperty("docukore.platform.schema")).schema());
        assertEquals("public", environment.getProperty("spring.datasource.hikari.schema"));
        assertEquals("public", environment.getProperty("spring.flyway.schemas"));
        assertEquals("public", environment.getProperty("spring.flyway.default-schema"));
        assertEquals("false", environment.getProperty("spring.flyway.create-schemas"));
        assertEquals("public.spring_session", environment.getProperty("spring.session.jdbc.table-name"));
    }

    @Test
    void defaultPublicSchemaInTestDatabaseRetainsExpectedUsageAndRuntimeRestrictions() throws Exception
    {
        try (Connection migrator = OwnedTestDatabase.connection();
             Connection runtime = OwnedTestDatabase.runtimeConnection())
        {
            assertFalse(queryBoolean(runtime,
                "SELECT pg_catalog.has_schema_privilege(current_user, 'public', 'CREATE')"));
            assertTrue(queryBoolean(runtime,
                "SELECT pg_catalog.has_schema_privilege(current_user, 'public', 'USAGE')"));
            assertTrue(queryBoolean(migrator,
                "SELECT pg_catalog.has_schema_privilege(current_user, 'public', 'USAGE')"));

            runtime.setAutoCommit(false);
            try
            {
                assertSqlDenied(runtime, "CREATE TABLE public.runtime_denied_public_probe (id integer)");
            } finally
            {
                runtime.rollback();
            }
        }
    }

    private static ConfigurableApplicationContext startApplication(String platformSchema)
    {
        Map<String, String> installationValues = new LinkedHashMap<>();
        installationValues.put("DOCUKORE_PLATFORM_SCHEMA", platformSchema);
        installationValues.put("SERVER_PORT", "0");
        installationValues.put("DB_URL", OwnedTestDatabase.jdbcUrl());
        installationValues.put("DB_USERNAME", OwnedTestDatabase.runtimeUsername());
        installationValues.put("DB_PASSWORD", OwnedTestDatabase.runtimePassword());
        installationValues.put("DOCUKORE_MIGRATION_URL", OwnedTestDatabase.jdbcUrl());
        installationValues.put("DOCUKORE_MIGRATION_USERNAME", OwnedTestDatabase.username());
        installationValues.put("DOCUKORE_MIGRATION_PASSWORD", OwnedTestDatabase.password());
        installationValues.put("DOCUKORE_PROVISIONING_URL", OwnedTestDatabase.jdbcUrl());
        installationValues.put("DOCUKORE_PROVISIONING_USERNAME", OwnedTestDatabase.username());
        installationValues.put("DOCUKORE_PROVISIONING_PASSWORD", OwnedTestDatabase.password());

        ApplicationEnvironment.Prepared prepared = ApplicationEnvironment.resolve(
            installationValues, new String[0], "local", null);

        Map<String, Object> testPoolBounds = new LinkedHashMap<>();
        testPoolBounds.put("spring.datasource.hikari.maximum-pool-size", "2");
        testPoolBounds.put("spring.datasource.hikari.minimum-idle", "1");
        testPoolBounds.put("spring.flyway.baseline-on-migrate", "false");

        SpringApplication app = new SpringApplication(DocukoreApplication.class);
        app.setBannerMode(Banner.Mode.OFF);
        app.setEnvironment(prepared.environment());
        app.setAddCommandLineProperties(false);
        app.setDefaultProperties(testPoolBounds);
        return app.run();
    }

    private static void assertSqlDenied(Connection connection, String sql) throws SQLException
    {
        try (Statement savepoint = connection.createStatement())
        {
            savepoint.execute("SAVEPOINT denied_probe");
        }
        SQLException failure = assertThrows(SQLException.class, () ->
        {
            try (Statement statement = connection.createStatement())
            {
                statement.execute(sql);
            }
        });
        assertEquals("42501", failure.getSQLState());
        try (Statement rollback = connection.createStatement())
        {
            rollback.execute("ROLLBACK TO SAVEPOINT denied_probe");
        }
    }

    private static String queryString(Connection connection, String sql) throws SQLException
    {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql))
        {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static long queryLong(Connection connection, String sql) throws SQLException
    {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql))
        {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    private static boolean queryBoolean(Connection connection, String sql, String... parameters) throws SQLException
    {
        try (PreparedStatement statement = connection.prepareStatement(sql))
        {
            for (int index = 0; index < parameters.length; index++)
            {
                statement.setString(index + 1, parameters[index]);
            }
            try (ResultSet rows = statement.executeQuery())
            {
                assertTrue(rows.next());
                return rows.getBoolean(1);
            }
        }
    }
}

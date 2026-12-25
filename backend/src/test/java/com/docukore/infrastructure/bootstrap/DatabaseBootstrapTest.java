package com.docukore.infrastructure.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Focused process-boundary and catalog guards without PostgreSQL, Spring or infrastructure startup. */
class DatabaseBootstrapTest
{
    @Test
    void acceptsOnlyThreeExplicitModes()
    {
        assertEquals(BootstrapMode.DEVELOPMENT, BootstrapMode.parse(new String[] {"development"}));
        assertEquals(BootstrapMode.TEST, BootstrapMode.parse(new String[] {"test"}));
        assertEquals(BootstrapMode.RESET_DEVELOPMENT, BootstrapMode.parse(new String[] {"reset-development"}));
        assertThrows(BootstrapFailure.class, () -> BootstrapMode.parse(new String[] {"production"}));
        assertThrows(BootstrapFailure.class,
            () -> BootstrapMode.parse(new String[] {"development", "fixture-password"}));
        assertThrows(BootstrapFailure.class, () -> BootstrapMode.parse(new String[0]));
    }

    @Test
    void sanitizedFailureNeverEchoesArgumentsOrPaths()
    {
        ByteArrayOutputStream success = new ByteArrayOutputStream();
        ByteArrayOutputStream failure = new ByteArrayOutputStream();
        int status = DatabaseBootstrap.run(new String[] {"fixture-sensitive-argument"}, java.util.Map.of(),
            new PrintStream(success), new PrintStream(failure));
        assertEquals(1, status);
        assertEquals("", success.toString(StandardCharsets.UTF_8));
        assertEquals("BOOTSTRAP_MODE_INVALID", failure.toString(StandardCharsets.UTF_8).strip());
        assertFalse(failure.toString(StandardCharsets.UTF_8).contains("fixture"));
    }

    @Test
    void rejectsMissingProtectedConfigWithoutConnecting()
    {
        ByteArrayOutputStream failure = new ByteArrayOutputStream();
        int status = DatabaseBootstrap.run(new String[] {"development"}, null,
            new PrintStream(new ByteArrayOutputStream()), new PrintStream(failure));
        assertEquals(1, status);
        assertEquals("BOOTSTRAP_CONFIG_REQUIRED", failure.toString(StandardCharsets.UTF_8).strip());
    }

    @Test
    void safeFailureHasNoCauseOrStackTrace()
    {
        BootstrapFailure failure = new BootstrapFailure("BOOTSTRAP_DATABASE_FAILED");
        assertNull(failure.getCause());
        assertEquals(0, failure.getStackTrace().length);
        assertEquals(0, failure.getSuppressed().length);
    }

    @Test
    void escapesPasswordLiteralAndNeverAltersExistingRoles()
    {
        String sql = DatabaseBootstrap.createRoleSql("docukore_app", "fixture'\\password");
        assertTrue(sql.startsWith("CREATE ROLE docukore_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE"));
        assertTrue(sql.contains("NOREPLICATION NOBYPASSRLS"));
        assertTrue(sql.endsWith("PASSWORD E'fixture''\\\\password'"));
        assertFalse(sql.contains("ALTER ROLE"));
        assertThrows(BootstrapFailure.class,
            () -> DatabaseBootstrap.createRoleSql("docukore_app; DROP ROLE fixture", "fixture"));
        assertThrows(BootstrapFailure.class, () -> DatabaseBootstrap.createRoleSql("docukore", "fixture"));
        assertThrows(BootstrapFailure.class,
            () -> DatabaseBootstrap.createRoleSql("docukore_app", "fixture\npassword"));
    }

    @Test
    void requiresConfiguredSuperuserIdentityAndActualMaintenanceDatabase() throws SQLException
    {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet row = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getLong(1)).thenReturn(10L);
        when(row.getBoolean(2)).thenReturn(true);
        when(row.getString(3)).thenReturn("docukore");
        when(row.getString(4)).thenReturn("docukore");
        when(row.getString(5)).thenReturn("postgres");
        DatabaseBootstrap.verifyAuthority(connection, "docukore");
        when(row.getLong(1)).thenReturn(42L);
        DatabaseBootstrap.verifyAuthority(connection, "docukore");
        when(row.getBoolean(2)).thenReturn(false);
        assertThrows(BootstrapFailure.class, () -> DatabaseBootstrap.verifyAuthority(connection, "docukore"));
        when(row.getBoolean(2)).thenReturn(true);
        when(row.getString(4)).thenReturn("other_admin");
        assertThrows(BootstrapFailure.class, () -> DatabaseBootstrap.verifyAuthority(connection, "docukore"));
        when(row.getString(4)).thenReturn("docukore");
        when(row.getString(5)).thenReturn("docukore");
        assertThrows(BootstrapFailure.class, () -> DatabaseBootstrap.verifyAuthority(connection, "docukore"));
    }

    @Test
    void rejectsElevatedExistingRoleMembershipAndDatabaseOwnership() throws SQLException
    {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet row = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getBoolean(1)).thenReturn(true);
        DatabaseBootstrap.verifyRestrictedRole(connection, "docukore_test_runner");
        for (int flag = 2; flag <= 8; flag++)
        {
            when(row.getBoolean(flag)).thenReturn(true);
            assertThrows(BootstrapFailure.class,
                () -> DatabaseBootstrap.verifyRestrictedRole(connection, "docukore_test_runner"));
            when(row.getBoolean(flag)).thenReturn(false);
        }
        when(row.getBoolean(1)).thenReturn(false);
        assertThrows(BootstrapFailure.class,
            () -> DatabaseBootstrap.verifyRestrictedRole(connection, "docukore_test_runner"));
    }

    @Test
    void configureTargetDatabasePreparesDefaultPublicSchemaCompatibility() throws SQLException
    {
        List<String> executedSql = new ArrayList<>();
        Connection connection = mockTargetDatabaseConnection(executedSql, "pg_database_owner", null, false);

        DatabaseBootstrap.configureTargetDatabase(connection,
            new DatabaseBootstrap.Target("docukore", "docukore_migrator", "migration.password", "public"),
            true, "docukore");

        assertEquals(List.of(
            "REVOKE ALL ON DATABASE docukore FROM PUBLIC",
            "REVOKE CREATE, TEMPORARY ON DATABASE docukore FROM docukore_app",
            "GRANT CONNECT ON DATABASE docukore TO docukore_app",
            "GRANT CONNECT, CREATE ON DATABASE docukore TO docukore_migrator",
            "REVOKE CREATE ON SCHEMA public FROM PUBLIC",
            "REVOKE CREATE ON SCHEMA public FROM docukore_app",
            "GRANT USAGE ON SCHEMA public TO docukore_app",
            "GRANT USAGE, CREATE ON SCHEMA public TO docukore_migrator",
            "ALTER SCHEMA public OWNER TO docukore_migrator"), executedSql);
        verify(connection).commit();
    }

    @Test
    void configureTargetDatabaseCreatesAbsentCustomPlatformSchemaOwnedByMigratorWithoutGrantingPublic()
        throws SQLException
    {
        List<String> executedSql = new ArrayList<>();
        Connection connection = mockTargetDatabaseConnection(executedSql, "pg_database_owner", null, false);

        DatabaseBootstrap.configureTargetDatabase(connection,
            new DatabaseBootstrap.Target("docukore", "docukore_migrator", "migration.password", "docukore_platform"),
            false, "docukore");

        assertEquals(List.of(
            "REVOKE ALL ON DATABASE docukore FROM PUBLIC",
            "REVOKE CREATE, TEMPORARY ON DATABASE docukore FROM docukore_app",
            "GRANT CONNECT ON DATABASE docukore TO docukore_app",
            "GRANT CONNECT, CREATE ON DATABASE docukore TO docukore_migrator",
            "REVOKE CREATE ON SCHEMA public FROM PUBLIC",
            "REVOKE CREATE ON SCHEMA public FROM docukore_app",
            "CREATE SCHEMA \"docukore_platform\" AUTHORIZATION docukore_migrator",
            "REVOKE ALL ON SCHEMA \"docukore_platform\" FROM PUBLIC",
            "REVOKE CREATE ON SCHEMA \"docukore_platform\" FROM docukore_app",
            "GRANT USAGE ON SCHEMA \"docukore_platform\" TO docukore_app",
            "GRANT USAGE, CREATE ON SCHEMA \"docukore_platform\" TO docukore_migrator"), executedSql);
        assertFalse(executedSql.stream().anyMatch(sql -> sql.startsWith("GRANT ") && sql.contains("SCHEMA public")));
        assertFalse(executedSql.stream().anyMatch(sql -> sql.startsWith("ALTER SCHEMA public")));
        verify(connection).commit();
    }

    @Test
    void configureTargetDatabasePreservesExistingCustomSchemaOwnedByMigratorAndRejectsForeignOwner()
        throws SQLException
    {
        List<String> executedSql = new ArrayList<>();
        Connection valid = mockTargetDatabaseConnection(executedSql, "pg_database_owner", "docukore_migrator", true);

        DatabaseBootstrap.configureTargetDatabase(valid,
            new DatabaseBootstrap.Target("docukore", "docukore_migrator", "migration.password", "docukore_platform"),
            false, "docukore");

        assertFalse(executedSql.stream().anyMatch(sql -> sql.startsWith("CREATE SCHEMA")));
        assertTrue(executedSql.contains("GRANT USAGE ON SCHEMA \"docukore_platform\" TO docukore_app"));
        assertTrue(executedSql.contains("GRANT USAGE, CREATE ON SCHEMA \"docukore_platform\" TO docukore_migrator"));
        verify(valid).commit();

        Connection foreignOwner = mockTargetDatabaseConnection(
            new ArrayList<>(), "pg_database_owner", "docukore", true);
        BootstrapFailure failure = assertThrows(BootstrapFailure.class,
            () -> DatabaseBootstrap.configureTargetDatabase(foreignOwner,
                new DatabaseBootstrap.Target("docukore", "docukore_migrator", "migration.password",
                    "docukore_platform"),
                false, "docukore"));
        assertEquals("BOOTSTRAP_SCHEMA_OWNER_INVALID", failure.getMessage());
        verify(foreignOwner).rollback();
    }

    private static Connection mockTargetDatabaseConnection(List<String> executedSql, String publicOwner,
        String customOwner, boolean customExists) throws SQLException
    {
        Connection connection = mock(Connection.class);
        Statement ddl = mock(Statement.class);
        when(connection.createStatement()).thenReturn(ddl);
        when(ddl.execute(anyString())).thenAnswer(invocation ->
        {
            executedSql.add(invocation.getArgument(0));
            return false;
        });
        when(connection.prepareStatement(anyString())).thenAnswer(invocation ->
        {
            String sql = invocation.getArgument(0);
            PreparedStatement statement = mock(PreparedStatement.class);
            ResultSet rows = mock(ResultSet.class);
            when(statement.executeQuery()).thenReturn(rows);
            if (sql.contains("SELECT pg_catalog.pg_get_userbyid(nspowner)"))
            {
                String[] queried = new String[1];
                org.mockito.Mockito.doAnswer(param ->
                {
                    queried[0] = param.getArgument(1);
                    return null;
                }).when(statement).setString(org.mockito.ArgumentMatchers.eq(1), anyString());
                when(rows.next()).thenAnswer(call ->
                    "public".equals(queried[0]) ? publicOwner != null : customOwner != null);
                when(rows.getString(1)).thenAnswer(call ->
                    "public".equals(queried[0]) ? publicOwner : customOwner);
            } else if (sql.startsWith("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_class"))
            {
                when(rows.next()).thenReturn(true);
                when(rows.getBoolean(1)).thenReturn(false);
            } else if (sql.equals("SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?"))
            {
                when(rows.next()).thenReturn(customExists);
            } else if (sql.startsWith("SELECT has_database_privilege"))
            {
                when(rows.next()).thenReturn(true);
                when(rows.getBoolean(1)).thenReturn(true);
                when(rows.getBoolean(2)).thenReturn(false);
                when(rows.getBoolean(3)).thenReturn(false);
                when(rows.getBoolean(4)).thenReturn(false);
            }
            return statement;
        });
        return connection;
    }
}

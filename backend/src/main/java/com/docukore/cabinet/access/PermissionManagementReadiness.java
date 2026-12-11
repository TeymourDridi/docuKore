package com.docukore.cabinet.access;

import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.platform.PlatformProperties;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import org.hibernate.Session;
import org.slf4j.Logger;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** Checks each platform grant view independently of tenant record-deletion readiness. */
@Component
public class PermissionManagementReadiness
{
    /** Permission-view diagnostics contain only server-selected platform metadata. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("access");

    /** Restricted platform view for ordinary write grants. */
    private static final String WRITE_VIEW = "read_write_permissions";
    /** Restricted platform view for deletion grants. */
    private static final String DELETE_VIEW = "record_deletion_permissions";
    /** Catalog-only check for the exact privileges used by grant and revoke statements. */
    private static final String READY = """
        SELECT EXISTS (
            SELECT 1 FROM pg_catalog.pg_namespace n
            JOIN pg_catalog.pg_class v ON v.relnamespace = n.oid
            WHERE n.nspname = ? AND v.relname = ? AND v.relkind = 'v'
                AND pg_catalog.has_schema_privilege(n.oid, 'USAGE')
                AND NOT EXISTS (
                    SELECT 1 FROM (VALUES ('id', 'INSERT'), ('membership_id', 'INSERT'),
                        ('permission_code', 'INSERT'), ('granted_at', 'INSERT'), ('granted_by', 'INSERT'),
                        ('membership_id', 'SELECT'), ('revoked_at', 'SELECT'), ('revoked_at', 'UPDATE'))
                        AS required(column_name, privilege)
                    LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = v.oid
                        AND a.attname = required.column_name AND a.attnum > 0 AND NOT a.attisdropped
                    WHERE pg_catalog.has_column_privilege(v.oid, a.attnum, required.privilege)
                        IS DISTINCT FROM true
                )
        )
        """;

    /** Uses the runtime datasource for capability and list reads. */
    private final JdbcTemplate jdbc;
    /** Trusted platform schema; never inferred from the current search path. */
    private final String schema;

    public PermissionManagementReadiness(DataSource dataSource, PlatformProperties platform)
    {
        this.jdbc = new JdbcTemplate(dataSource);
        this.schema = platform.schema();
    }

    public boolean isWritePermissionReady()
    {
        return isReady(WRITE_VIEW);
    }

    public boolean isDeletePermissionReady()
    {
        return isReady(DELETE_VIEW);
    }

    public boolean isWritePermissionReady(EntityManager entityManager)
    {
        return isReady(entityManager, WRITE_VIEW);
    }

    public boolean isDeletePermissionReady(EntityManager entityManager)
    {
        return isReady(entityManager, DELETE_VIEW);
    }

    private boolean isReady(String view)
    {
        try
        {
            return Boolean.TRUE.equals(jdbc.queryForObject(READY, Boolean.class, schema, view));
        } catch (DataAccessException failure)
        {
            reportFailure(view, "CATALOG_QUERY", failure.getMostSpecificCause(),
                failure instanceof org.springframework.jdbc.CannotGetJdbcConnectionException);
            throw failure;
        }
    }

    private boolean isReady(EntityManager entityManager, String view)
    {
        if (!entityManager.isJoinedToTransaction())
        {
            throw new IllegalStateException("Permission readiness requires a joined transaction");
        }
        return entityManager.unwrap(Session.class).doReturningWork(connection ->
        {
            try
            {
                return isReady(connection, view);
            } catch (SQLException failure)
            {
                reportFailure(view, "TRANSACTION_CATALOG_QUERY", failure, false);
                throw new PersistenceException("Permission readiness check failed", failure);
            }
        });
    }

    private void reportFailure(String view, String stage, Throwable original, boolean acquiringConnection)
    {
        SQLException driver = original instanceof SQLException jdbcFailure ? jdbcFailure : null;
        var event = INTERNAL.atError();
        if (!acquiringConnection)
        {
            event.setCause(original);
        }
        event.log("event=PERMISSION_MANAGEMENT_READINESS_FAILED stage={} reason=DATABASE schema={} view={} "
            + "sqlState={} vendorCode={} exceptionClass={} sql={}", stage, schema, view,
            driver == null ? null : driver.getSQLState(), driver == null ? null : driver.getErrorCode(),
            original.getClass().getName(), READY);
    }

    private boolean isReady(Connection connection, String view) throws SQLException
    {
        try (var statement = connection.prepareStatement(READY))
        {
            statement.setString(1, schema);
            statement.setString(2, view);
            try (var row = statement.executeQuery())
            {
                return row.next() && row.getBoolean(1);
            }
        }
    }
}

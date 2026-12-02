package com.docukore.tenant;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/** Checks only the database privileges needed to enable deletion, without reading tenant Flyway history. */
@Component
public class TenantDeletionReadiness
{
    /** Fixed privilege check, with the schema supplied exclusively by the trusted tenant context. */
    private static final String READY = """
        WITH tenant AS (
            SELECT CAST(? AS text) AS schema_name
        ), alerts AS (
            SELECT pg_catalog.to_regclass(pg_catalog.format('%I.patient_medical_alerts', schema_name)) AS relation
            FROM tenant
        )
        SELECT COALESCE(pg_catalog.has_schema_privilege(pg_catalog.to_regnamespace(schema_name), 'USAGE'), false)
            AND COALESCE(pg_catalog.has_function_privilege(pg_catalog.to_regprocedure(
                pg_catalog.format('%I.patient_deletion_impact(uuid, uuid)', schema_name)), 'EXECUTE'), false)
            AND NOT EXISTS (
                SELECT 1 FROM (VALUES ('patients'), ('consultations'), ('patient_allergies'),
                    ('patient_conditions'), ('patient_medical_alerts')) AS required(table_name)
                WHERE pg_catalog.has_table_privilege(pg_catalog.to_regclass(
                    pg_catalog.format('%I.%I', schema_name, table_name)), 'DELETE') IS DISTINCT FROM true
            )
            AND NOT EXISTS (
                SELECT 1 FROM alerts CROSS JOIN (VALUES ('id'), ('patient_id'), ('alert_description'),
                    ('is_active'), ('created_at')) AS required(column_name)
                LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = alerts.relation
                    AND a.attname = required.column_name AND a.attnum > 0 AND NOT a.attisdropped
                WHERE pg_catalog.has_column_privilege(alerts.relation, a.attnum, 'SELECT') IS DISTINCT FROM true
            )
        FROM tenant
        """;

    /** Catalog queries run with the existing runtime role. */
    private final JdbcTemplate jdbc;

    public TenantDeletionReadiness(DataSource dataSource)
    {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    public boolean isReady()
    {
        return Boolean.TRUE.equals(jdbc.queryForObject(READY, Boolean.class, TenantContext.getSchemaName()));
    }

    public void requireReady()
    {
        if (!isReady())
        {
            throw new Unavailable();
        }
    }

    /** The trusted tenant schema does not yet support permanent deletion. */
    public static final class Unavailable extends RuntimeException
    {
    }
}

package com.docukore.tenant;

import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import org.slf4j.Logger;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/** Checks only the database privileges needed to enable deletion, without reading tenant Flyway history. */
@Component
public class TenantDeletionReadiness
{
    /** Privilege and catalog diagnostics are never ordinary console events. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("tenant");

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
        String schema;
        try
        {
            schema = TenantContext.getSchemaName();
        } catch (IllegalStateException failure)
        {
            INTERNAL.error("event=TENANT_DELETION_READINESS_FAILED stage=DELETE_READINESS reason=NO_CONTEXT");
            throw failure;
        }
        var cabinetId = TenantContext.requireCabinetId();
        boolean ready;
        try
        {
            ready = Boolean.TRUE.equals(jdbc.queryForObject(READY, Boolean.class, schema));
        } catch (DataAccessException failure)
        {
            CabinetTenantSchemaMapper.reportCatalogFailure("TENANT_DELETION_READINESS_FAILED", "DELETE_READINESS",
                cabinetId, schema, READY, failure);
            throw failure;
        }
        if (!ready)
        {
            INTERNAL.warn("event=TENANT_DELETION_NOT_READY stage=DELETE_READINESS cabinetId={} schema={}",
                cabinetId, schema);
        }
        return ready;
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

package com.docukore.tenant;

import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.infrastructure.configuration.PlatformProperties;
import org.hibernate.context.spi.TenantSchemaMapper;
import org.slf4j.Logger;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

public final class CabinetTenantSchemaMapper implements TenantSchemaMapper<UUID>
{

    /** Permanent catalog evidence and captured bindings belong only in the private sink. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("tenant");

    /** JdbcTemplate for platform schema access. */
    private final JdbcTemplate platformJdbc;
    /** SQL query for cabinet schema identity resolution. */
    private final String identityQuery;

    public CabinetTenantSchemaMapper(JdbcTemplate platformJdbc)
    {
        this(platformJdbc, "public");
    }

    public CabinetTenantSchemaMapper(JdbcTemplate platformJdbc, PlatformProperties platform)
    {
        this(platformJdbc, platform.schema());
    }

    public CabinetTenantSchemaMapper(JdbcTemplate platformJdbc, String platformSchema)
    {
        this.platformJdbc = platformJdbc;
        String platform = '"' + new PlatformProperties(platformSchema).schema() + '"';
        this.identityQuery = """
            SELECT a.schema_name
            FROM %1$s.cabinets c
            JOIN %1$s.cabinet_schema_allocations a
                ON a.cabinet_id = c.id AND a.schema_name = c.schema_name
            JOIN pg_catalog.pg_namespace n ON n.nspname = a.schema_name
            WHERE c.id = ? AND (
                (a.allocation_kind = 'SEQUENTIAL' AND EXISTS (
                    SELECT 1 FROM %1$s.cabinet_schema_creation_receipts r
                    WHERE r.cabinet_id = a.cabinet_id AND r.reservation_id = a.reservation_id
                        AND r.schema_name = a.schema_name
                        AND r.namespace_oid = n.oid::bigint AND r.owner_oid = n.nspowner::bigint
                ))
                OR (a.allocation_kind = 'LEGACY' AND EXISTS (
                    SELECT 1 FROM %1$s.cabinet_legacy_schema_observations o
                    WHERE o.cabinet_id = a.cabinet_id AND o.reservation_id = a.reservation_id
                        AND o.schema_name = a.schema_name
                        AND o.namespace_oid = n.oid::bigint AND o.owner_oid = n.nspowner::bigint
                ))
            )
            """.formatted(platform);
    }

    @Override
    public String schemaName(UUID cabinetId)
    {
        // Hibernate may already hold the pool's only connection: use the captured binding only.
        try
        {
            TenantContext.requireMatches(cabinetId);
        } catch (IllegalStateException failure)
        {
            boolean bound = TenantContext.isPresent();
            INTERNAL.warn("event=TENANT_SCHEMA_RESOLUTION_FAILED stage=BOUND_SCHEMA reason={} cabinetId={} schema={}",
                bound ? "MISMATCH" : "NO_CONTEXT", bound ? TenantContext.requireCabinetId() : null,
                bound ? TenantContext.getSchemaName() : null);
            throw failure;
        }
        return TenantContext.getSchemaName();
    }

    /**
     * Validates permanent platform/catalog evidence before opening tenant persistence.
     *
     * @param cabinetId the cabinet identifier
     * @return the resolved schema name
     */
    public String resolveSchemaName(UUID cabinetId)
    {
        if (cabinetId == null || cabinetId.equals(new UUID(0, 0)))
        {
            throw new IllegalArgumentException("A valid cabinet UUID is required");
        }
        List<String> schemas;
        try
        {
            schemas = platformJdbc.query(identityQuery, (row, index) -> row.getString("schema_name"), cabinetId);
        } catch (DataAccessException failure)
        {
            reportCatalogFailure("TENANT_SCHEMA_RESOLUTION_FAILED", "IDENTITY", cabinetId, null, identityQuery,
                failure);
            throw failure;
        }
        if (schemas.size() != 1)
        {
            INTERNAL.warn("event=TENANT_SCHEMA_RESOLUTION_FAILED stage=IDENTITY reason=EVIDENCE_COUNT cabinetId={} "
                + "matches={}", cabinetId, schemas.size());
            throw new IllegalStateException("Cabinet schema identity is unavailable or invalid");
        }
        String schema = schemas.getFirst();
        INTERNAL.debug("event=TENANT_SCHEMA_RESOLVED stage=IDENTITY cabinetId={} schema={}", cabinetId, schema);
        return schema;
    }

    static void reportCatalogFailure(String event, String stage, UUID cabinetId, String schema, String sql,
        DataAccessException failure)
    {
        Throwable original = failure.getMostSpecificCause();
        SQLException driver = original instanceof SQLException jdbc ? jdbc : null;
        var record = INTERNAL.atError();
        // A datasource acquisition error can contain a credential-bearing connection string, not a rejected query.
        if (!(failure instanceof org.springframework.jdbc.CannotGetJdbcConnectionException))
        {
            record.setCause(driver == null ? failure : driver);
        }
        record.log("event={} stage={} reason=DATABASE cabinetId={} schema={} sqlState={} vendorCode={} "
            + "exceptionClass={} sql={}", event, stage, cabinetId, schema, driver == null ? null : driver.getSQLState(),
            driver == null ? null : driver.getErrorCode(), original.getClass().getName(), sql);
    }
}

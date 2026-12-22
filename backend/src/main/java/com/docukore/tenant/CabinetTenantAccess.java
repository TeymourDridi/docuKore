package com.docukore.tenant;

import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.infrastructure.configuration.PlatformProperties;
import org.slf4j.Logger;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

@Component
public final class CabinetTenantAccess
{

    /** Detailed events use backend-resolved catalog evidence and the actual binding outcome. */
    private static final Logger INTERNAL = PrivateDiagnostics.logger("tenant");

    /** JdbcTemplate for platform schema access. */
    private final JdbcTemplate platformJdbc;
    /** Mapper for cabinet-to-schema resolution. */
    private final CabinetTenantSchemaMapper schemaMapper;
    /** Pre-formatted SQL query for cabinet availability checks. */
    private final String availabilityQuery;

    public CabinetTenantAccess(JdbcTemplate platformJdbc, CabinetTenantSchemaMapper schemaMapper,
            PlatformProperties platform)
    {
        this.platformJdbc = platformJdbc;
        this.schemaMapper = schemaMapper;
        String platformSchema = '"' + new PlatformProperties(platform.schema()).schema() + '"';
        this.availabilityQuery = """
            SELECT EXISTS (
                SELECT 1 FROM %s.cabinets c
                WHERE c.id = ? AND c.provisioning_status = 'ACTIVE'
                    AND c.administrative_status = 'AVAILABLE' AND c.schema_name = ?
                    AND c.provisioned_at IS NOT NULL AND c.migration_status = 'READY'
            )
            """.formatted(platformSchema);
    }

    /**
     * Opens the trusted tenant scope for an active, ready cabinet after upstream authorization.
     *
     * @param cabinetId the trusted cabinet UUID
     * @return the owner-thread scope for the resolved tenant
     */
    public TenantContext.Scope open(UUID cabinetId)
    {
        if (cabinetId == null || cabinetId.equals(new UUID(0, 0)))
        {
            INTERNAL.warn("event=TENANT_CONTEXT_OPEN_FAILED stage=INPUT reason=INVALID_CABINET");
            throw new IllegalArgumentException("A valid cabinet UUID is required");
        }
        if (TenantContext.isPresent() || TransactionSynchronizationManager.isActualTransactionActive())
        {
            INTERNAL.warn("event=TENANT_CONTEXT_OPEN_FAILED stage=PRECONDITION contextPresent={} transactionActive={}",
                TenantContext.isPresent(), TransactionSynchronizationManager.isActualTransactionActive());
            throw new IllegalStateException("Select tenant before starting persistence");
        }

        String resolvedSchema = schemaMapper.resolveSchemaName(cabinetId);
        Boolean available;
        try
        {
            available = platformJdbc.queryForObject(availabilityQuery, Boolean.class, cabinetId, resolvedSchema);
        } catch (DataAccessException failure)
        {
            CabinetTenantSchemaMapper.reportCatalogFailure("TENANT_CONTEXT_OPEN_FAILED", "AVAILABILITY",
                cabinetId, resolvedSchema, availabilityQuery, failure);
            throw failure;
        }
        if (!Boolean.TRUE.equals(available))
        {
            INTERNAL.warn("event=TENANT_CONTEXT_OPEN_FAILED stage=AVAILABILITY reason=NOT_READY cabinetId={} schema={}",
                cabinetId, resolvedSchema);
            throw new IllegalStateException("Cabinet is unavailable or its schema mapping is invalid");
        }

        TenantContext.Scope scope;
        try
        {
            scope = TenantContext.open(cabinetId, resolvedSchema);
        } catch (IllegalArgumentException | IllegalStateException failure)
        {
            INTERNAL.error("event=TENANT_CONTEXT_OPEN_FAILED stage=BINDING cabinetId={} schema={}",
                cabinetId, resolvedSchema, failure);
            throw failure;
        }
        INTERNAL.debug("event=TENANT_CONTEXT_OPENED stage=BINDING cabinetId={} schema={}", cabinetId, resolvedSchema);
        return scope;
    }
}
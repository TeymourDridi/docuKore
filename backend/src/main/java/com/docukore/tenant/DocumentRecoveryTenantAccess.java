package com.docukore.tenant;

import com.docukore.platform.PlatformProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** Trusted scheduled document recovery only; never use this gateway to authorize a clinical request. */
@Component
public final class DocumentRecoveryTenantAccess
{
    /** Platform reads are performed before opening tenant persistence. */
    private final JdbcTemplate platform;
    /** Revalidates the registered cabinet/schema readiness immediately before opening a scope. */
    private final CabinetTenantAccess tenants;
    /** Fixed trusted platform lookup, not a client-supplied schema selector. */
    private final String readyQuery;

    public DocumentRecoveryTenantAccess(DataSource dataSource, PlatformProperties properties,
                                       CabinetTenantAccess tenants)
    {
        this.platform = new JdbcTemplate(dataSource);
        this.tenants = tenants;
        String schema = '"' + new PlatformProperties(properties.schema()).schema() + '"';
        this.readyQuery = "SELECT id FROM " + schema + ".cabinets WHERE provisioning_status = 'ACTIVE'"
            + " AND administrative_status = 'AVAILABLE' AND provisioned_at IS NOT NULL"
            + " AND migration_status = 'READY' ORDER BY id";
    }

    public List<UUID> readyCabinets()
    {
        return platform.query(readyQuery, (rows, index) -> rows.getObject(1, UUID.class));
    }

    /**
     * Runs only recovery of journaled operations; callers must never accept a target from an HTTP request here.
     *
     * @param cabinetId cabinet enumerated from trusted platform metadata
     * @param operation fixed recovery operation that establishes its own short tenant transactions
     * @param <T> operation result
     * @return recovery result, after disposing the tenant context even on failure
     */
    public <T> T execute(UUID cabinetId, Supplier<T> operation)
    {
        try (var scope = tenants.open(cabinetId))
        {
            return operation.get();
        }
    }
}

package com.docukore.platform.provisioning;

import com.docukore.infrastructure.configuration.PlatformProperties;
import org.flywaydb.core.Flyway;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant schema DDL creation, immutable creation-receipt verification, Flyway execution,
 * and tenant migration history validation.
 *
 * <p>Callers own transaction commit/rollback on the lock-owning connection {@code L}.
 * {@link #createSchemaWithReceipt} and {@link #verifyExistingSchemaReceipt} execute inside
 * the caller's transaction on {@code L}; {@link #applyTenantMigrations} uses Flyway's own
 * privileged connections and requires the caller to have committed prior DDL and released
 * platform row locks before invoking it.
 */
@Component
class CabinetSchemaProvisioner
{
    /** Privileged credentials and connection timeouts for tenant Flyway execution. */
    private final CabinetProvisioningProperties properties;

    /** Validated, double-quoted platform schema identifier. */
    private final String quotedPlatformSchema;

    CabinetSchemaProvisioner(CabinetProvisioningProperties properties, PlatformProperties platform)
    {
        this.properties = Objects.requireNonNull(properties, "Provisioning properties are required");
        String schema = Objects.requireNonNull(platform, "Platform properties are required").schema();
        this.quotedPlatformSchema = '"' + schema + '"';
    }

    /**
     * Creates the tenant schema and inserts its immutable creation receipt in the caller's transaction on {@code conn},
     * or verifies an already-receipted schema without recreating or adopting unreceipted namespaces.
     *
     * @param conn          caller-owned lock-holding physical connection in an open transaction
     * @param cabinetId     allocated cabinet UUID
     * @param schemaName    sequentially allocated tenant schema identifier
     * @param reservationId permanent allocation reservation UUID
     * @throws SQLException if catalog/receipt verification or schema DDL fails
     */
    void createSchemaWithReceipt(Connection conn, UUID cabinetId, String schemaName, UUID reservationId)
        throws SQLException
    {
        if (!schemaName.matches("^cabinet\\d{5,}$"))
        {
            throw new IllegalArgumentException("Invalid cabinet schema name format");
        }

        // A durable receipt forbids recreation even when its namespace is missing or replaced.
        try (PreparedStatement receiptCheck = conn.prepareStatement(
            "SELECT EXISTS (SELECT 1 FROM " + quotedPlatformSchema
                + ".cabinet_schema_creation_receipts WHERE cabinet_id = ? OR schema_name = ? OR reservation_id = ?)"))
        {
            receiptCheck.setObject(1, cabinetId);
            receiptCheck.setString(2, schemaName);
            receiptCheck.setObject(3, reservationId);
            try (ResultSet rs = receiptCheck.executeQuery())
            {
                if (!rs.next())
                {
                    throw new SQLException("Schema receipt check returned no result");
                }
                if (rs.getBoolean(1))
                {
                    verifyExistingSchemaReceipt(conn, cabinetId, schemaName, reservationId);
                    return;
                }
            }
        }

        // Existing unreceipted namespaces are never adopted.
        try (PreparedStatement checkStmt = conn.prepareStatement(
            "SELECT EXISTS(SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?)"))
        {
            checkStmt.setString(1, schemaName);
            try (ResultSet rs = checkStmt.executeQuery())
            {
                if (rs.next() && rs.getBoolean(1))
                {
                    verifyExistingSchemaReceipt(conn, cabinetId, schemaName, reservationId);
                    return;
                }
            }
        }

        try (PreparedStatement createStmt = conn.prepareStatement("CREATE SCHEMA " + schemaName))
        {
            createStmt.execute();
        }

        long namespaceOid;
        long ownerOid;
        try (PreparedStatement oidStmt = conn.prepareStatement(
            "SELECT oid::bigint, nspowner::bigint FROM pg_catalog.pg_namespace WHERE nspname = ?"))
        {
            oidStmt.setString(1, schemaName);
            try (ResultSet rs = oidStmt.executeQuery())
            {
                if (!rs.next())
                {
                    throw new SQLException("Created schema not found in catalog");
                }
                namespaceOid = rs.getLong(1);
                ownerOid = rs.getLong(2);
            }
        }

        try (PreparedStatement receiptStmt = conn.prepareStatement(
            "INSERT INTO " + quotedPlatformSchema + ".cabinet_schema_creation_receipts "
                + "(reservation_id, cabinet_id, schema_name, namespace_oid, owner_oid, created_at) "
                + "VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)"))
        {
            receiptStmt.setObject(1, reservationId);
            receiptStmt.setObject(2, cabinetId);
            receiptStmt.setString(3, schemaName);
            receiptStmt.setLong(4, namespaceOid);
            receiptStmt.setLong(5, ownerOid);
            receiptStmt.executeUpdate();
        }
    }

    /**
     * Verifies that the immutable creation receipt exists for {@code (cabinetId, schemaName, reservationId)}
     * and matches the current PostgreSQL {@code pg_namespace} OID and owner OID.
     *
     * @param conn          caller-owned lock-holding physical connection
     * @param cabinetId     cabinet UUID
     * @param schemaName    tenant schema name
     * @param reservationId permanent reservation UUID
     * @throws SQLException if the receipt or catalog identity is missing or mismatched
     */
    void verifyExistingSchemaReceipt(Connection conn, UUID cabinetId, String schemaName, UUID reservationId)
        throws SQLException
    {
        try (PreparedStatement stmt = conn.prepareStatement(
            "SELECT reservation_id, namespace_oid, owner_oid FROM " + quotedPlatformSchema
                + ".cabinet_schema_creation_receipts WHERE cabinet_id = ? AND schema_name = ?"))
        {
            stmt.setObject(1, cabinetId);
            stmt.setString(2, schemaName);
            try (ResultSet rs = stmt.executeQuery())
            {
                if (!rs.next())
                {
                    throw new SQLException("Existing schema has no creation receipt");
                }
                UUID receiptedReservationId = (UUID) rs.getObject("reservation_id");
                if (!reservationId.equals(receiptedReservationId))
                {
                    throw new SQLException("Schema receipt reservation does not match allocation");
                }
                long receiptedNamespaceOid = rs.getLong("namespace_oid");
                long receiptedOwnerOid = rs.getLong("owner_oid");

                try (PreparedStatement catalogStmt = conn.prepareStatement(
                    "SELECT oid::bigint, nspowner::bigint FROM pg_catalog.pg_namespace WHERE nspname = ?"))
                {
                    catalogStmt.setString(1, schemaName);
                    try (ResultSet catalogRs = catalogStmt.executeQuery())
                    {
                        if (!catalogRs.next())
                        {
                            throw new SQLException("Receipted schema missing from catalog");
                        }
                        long currentNamespaceOid = catalogRs.getLong(1);
                        long currentOwnerOid = catalogRs.getLong(2);

                        if (receiptedNamespaceOid != currentNamespaceOid
                            || receiptedOwnerOid != currentOwnerOid)
                        {
                            throw new SQLException(
                                "Schema catalog identity does not match creation receipt");
                        }
                    }
                }
            }
        }
    }

    /**
     * Runs versioned tenant Flyway migrations on Flyway's own privileged connections.
     * The caller must commit prior DDL and release platform row locks before calling this method.
     *
     * @param schemaName validated tenant schema name
     */
    void applyTenantMigrations(String schemaName)
    {
        Flyway flyway = TenantFlyway.configure(properties, schemaName).load();
        flyway.migrate();
    }

    /**
     * Verifies that all expected versioned SQL migrations in {@code flyway_schema_history_tenant} succeeded.
     *
     * @param conn       caller-owned lock-holding physical connection
     * @param schemaName validated tenant schema name
     * @throws SQLException                 if reading the Flyway history table fails
     * @throws CabinetProvisioningException with {@code TENANT_MIGRATIONS_INCOMPLETE} if history is incomplete
     */
    void validateTenantMigrations(Connection conn, String schemaName) throws SQLException
    {
        try (PreparedStatement history = conn.prepareStatement(
            "SELECT COUNT(*), MIN(version::int), MAX(version::int) FROM \"" + schemaName
                + "\".flyway_schema_history_tenant WHERE success = true AND type = 'SQL' "
                + "AND version ~ '^[0-9]+$'"))
        {
            try (ResultSet rs = history.executeQuery())
            {
                if (!rs.next() || rs.getInt(1) != TenantFlyway.MIGRATION_COUNT
                    || rs.getInt(2) != 1 || rs.getInt(3) != TenantFlyway.MIGRATION_COUNT)
                {
                    throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
                }
            }
        }
    }
}

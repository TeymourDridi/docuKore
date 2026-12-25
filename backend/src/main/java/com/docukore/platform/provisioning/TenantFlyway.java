package com.docukore.platform.provisioning;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationInfoService;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Single tenant Flyway configuration and canonical tenant migration completeness validator
 * shared by cabinet provisioning and automatic startup upgrades.
 */
final class TenantFlyway
{
    /** Total contiguous versioned SQL tenant migrations ({@code V1}..{@code V12}). */
    static final int MIGRATION_COUNT = 12;

    /** Latest versioned tenant migration identifier string. */
    static final String LATEST_VERSION = String.valueOf(MIGRATION_COUNT);

    private TenantFlyway()
    {
    }

    static FluentConfiguration configure(CabinetProvisioningProperties properties, String schemaName)
    {
        requireTrustedSchemaIdentifier(schemaName);
        return Flyway.configure()
            .dataSource(properties.url(), properties.username(), properties.password())
            .jdbcProperties(Map.of("connectTimeout", String.valueOf(properties.connectTimeout().toSeconds()),
                "socketTimeout", String.valueOf(properties.networkTimeout().toSeconds())))
            .schemas(schemaName)
            .defaultSchema(schemaName)
            .locations("classpath:db/migration/tenant")
            .table("flyway_schema_history_tenant")
            .createSchemas(false)
            .baselineOnMigrate(false)
            .validateOnMigrate(true)
            .cleanDisabled(true);
    }

    /**
     * Verifies that Flyway discovered the exact contiguous versioned tenant migration inventory
     * {@code V1}..{@code V12} on the classpath with no missing, duplicate, or unversioned scripts.
     *
     * @param info Flyway migration info snapshot
     * @throws CabinetProvisioningException with {@code TENANT_MIGRATIONS_INCOMPLETE} if the inventory is incomplete
     */
    static void validateDiscoveredInventory(MigrationInfoService info)
    {
        if (info == null)
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
        MigrationInfo[] all = info.all();
        if (all == null)
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
        Set<Integer> resolvedVersions = new HashSet<>(MIGRATION_COUNT);
        for (MigrationInfo migration : all)
        {
            if (migration == null || !migration.isVersioned() || migration.getVersion() == null
                || !migration.getState().isResolved())
            {
                throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
            }
            int parsed = parseContiguousVersion(migration.getVersion());
            if (!resolvedVersions.add(parsed))
            {
                throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
            }
        }
        if (resolvedVersions.size() != MIGRATION_COUNT)
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
    }

    /**
     * Verifies that Flyway's post-migration current entry is non-null, applied, and matches {@link #LATEST_VERSION}.
     *
     * @param info post-migration Flyway migration info snapshot
     * @return verified latest migration version string ({@link #LATEST_VERSION})
     * @throws CabinetProvisioningException with {@code TENANT_MIGRATIONS_INCOMPLETE} if current is null or mismatched
     */
    static String verifyCurrentAtLatest(MigrationInfoService info)
    {
        if (info == null)
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
        MigrationInfo current = info.current();
        if (current == null || current.getVersion() == null || !current.getState().isApplied())
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
        String currentVersion = current.getVersion().getVersion();
        if (!LATEST_VERSION.equals(currentVersion))
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
        return currentVersion;
    }

    /**
     * Canonical database-level verification of {@code flyway_schema_history_tenant}: requires every expected
     * contiguous SQL version {@code 1..MIGRATION_COUNT} to be present and successful, with zero failed rows
     * and zero unexpected versioned entries.
     *
     * @param conn       caller-owned physical connection
     * @param schemaName validated tenant schema name
     * @throws SQLException                 if reading the Flyway history table fails
     * @throws CabinetProvisioningException with {@code TENANT_MIGRATIONS_INCOMPLETE} if history is incomplete
     */
    static void validateAppliedHistory(Connection conn, String schemaName) throws SQLException
    {
        requireTrustedSchemaIdentifier(schemaName);
        try (PreparedStatement history = conn.prepareStatement(
            "SELECT COUNT(*), "
                + "COUNT(*) FILTER (WHERE NOT success), "
                + "COUNT(*) FILTER (WHERE success AND type = 'SQL' AND version ~ '^[0-9]+$'), "
                + "COUNT(DISTINCT version::int) FILTER (WHERE success AND type = 'SQL' AND version ~ '^[0-9]+$'), "
                + "MIN(version::int) FILTER (WHERE success AND type = 'SQL' AND version ~ '^[0-9]+$'), "
                + "MAX(version::int) FILTER (WHERE success AND type = 'SQL' AND version ~ '^[0-9]+$') "
                + "FROM \"" + schemaName + "\".flyway_schema_history_tenant"))
        {
            try (ResultSet rs = history.executeQuery())
            {
                if (!rs.next()
                    || rs.getInt(1) != MIGRATION_COUNT
                    || rs.getInt(2) != 0
                    || rs.getInt(3) != MIGRATION_COUNT
                    || rs.getInt(4) != MIGRATION_COUNT
                    || rs.getInt(5) != 1
                    || rs.getInt(6) != MIGRATION_COUNT)
                {
                    throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
                }
            }
        }
    }

    private static void requireTrustedSchemaIdentifier(String schemaName)
    {
        if (schemaName == null || !schemaName.matches("[a-z][a-z0-9_]{0,62}"))
        {
            throw new IllegalArgumentException("Invalid trusted tenant schema identifier");
        }
    }

    private static int parseContiguousVersion(MigrationVersion version)
    {
        String raw = version.getVersion();
        if (raw == null || !raw.matches("^[1-9][0-9]*$"))
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
        try
        {
            int parsed = Integer.parseInt(raw);
            if (parsed < 1 || parsed > MIGRATION_COUNT)
            {
                throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
            }
            return parsed;
        } catch (NumberFormatException invalid)
        {
            throw new CabinetProvisioningException("TENANT_MIGRATIONS_INCOMPLETE");
        }
    }
}

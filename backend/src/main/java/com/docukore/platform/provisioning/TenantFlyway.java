package com.docukore.platform.provisioning;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;

/** Single tenant Flyway configuration shared by provisioning and automatic startup upgrades. */
final class TenantFlyway
{
    static final int MIGRATION_COUNT = 12;

    private TenantFlyway()
    {
    }

    static FluentConfiguration configure(CabinetProvisioningProperties properties, String schemaName)
    {
        if (schemaName == null || !schemaName.matches("[a-z][a-z0-9_]{0,62}"))
        {
            throw new IllegalArgumentException("Invalid trusted tenant schema identifier");
        }
        return Flyway.configure()
            .dataSource(properties.url(), properties.username(), properties.password())
            .jdbcProperties(java.util.Map.of("connectTimeout", String.valueOf(properties.connectTimeout().toSeconds()),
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
}

package com.docukore.platform.migration;

import com.docukore.support.PostgresMigrationTest;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies Flyway discovery of the consolidated platform and tenant migration inventories. */
class MigrationDiscoveryIntegrationTest extends PostgresMigrationTest
{
    private static final List<String> PLATFORM_VERSIONS = List.of("1", "2", "3", "4", "5", "6");
    private static final List<String> PLATFORM_DESCRIPTIONS = List.of(
        "create accounts and installation",
        "create cabinet registry and schema allocations",
        "create memberships invitations and permission views",
        "create registration and trial lifecycle",
        "create spring session tables",
        "grant runtime platform access");
    private static final List<String> TENANT_VERSIONS = List.of(
        "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12");
    private static final List<String> TENANT_DESCRIPTIONS = List.of(
        "create patient core and identity",
        "create staff profiles",
        "create patient medical safety",
        "create audit logs",
        "create import infrastructure",
        "create consultations",
        "create patient deletion impact",
        "create appointments and agenda",
        "create prescriptions",
        "create patient documents and upload attempts",
        "support patient document deletion and erasure",
        "grant runtime tenant access");

    @Override
    protected boolean migratePlatformAtStart()
    {
        return false;
    }

    @Test
    void platformFlywayDiscoversExactlySixUniqueVersionedMigrations()
    {
        String schema = newSchema("platform");
        MigrationInfo[] discovered = discovered(platformFlyway(schema, "latest"));
        assertEquals(PLATFORM_VERSIONS, versions(discovered));
        assertEquals(PLATFORM_VERSIONS.getLast(), versions(discovered).getLast());
        assertEquals(PLATFORM_DESCRIPTIONS, descriptions(discovered));
    }

    @Test
    void tenantFlywayDiscoversExactlyTwelveUniqueVersionedMigrations()
    {
        String schema = newSchema("tenant");
        MigrationInfo[] discovered = discovered(tenantFlyway(schema, "latest"));
        assertEquals(TENANT_VERSIONS, versions(discovered));
        assertEquals(TENANT_VERSIONS.getLast(), versions(discovered).getLast());
        assertEquals(TENANT_DESCRIPTIONS, descriptions(discovered));
    }

    private static MigrationInfo[] discovered(Flyway flyway)
    {
        MigrationInfo[] migrations = flyway.info().all();
        assertTrue(Arrays.stream(migrations).allMatch(MigrationInfo::isVersioned));
        assertEquals(migrations.length, Arrays.stream(migrations).map(MigrationInfo::getVersion).distinct().count());
        return migrations;
    }

    private static List<String> versions(MigrationInfo[] migrations)
    {
        return Arrays.stream(migrations).map(MigrationInfo::getVersion).map(Object::toString).toList();
    }

    private static List<String> descriptions(MigrationInfo[] migrations)
    {
        return Arrays.stream(migrations).map(MigrationInfo::getDescription).toList();
    }
}

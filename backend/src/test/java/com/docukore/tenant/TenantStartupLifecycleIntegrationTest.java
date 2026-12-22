package com.docukore.tenant;

import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.support.TestSchemaAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A real application context must run startup migrations before accepting traffic, in either deployment mode. */
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantStartupLifecycleIntegrationTest extends SharedSpringBootTest
{
    /** Dedicated existing-test-database platform populated before application initialization. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("startup_platform");
    /** Tenant at V11 pending the final V12 grant, present before Spring and its Flyway initializer start. */
    private static final TestSchemaAllocator.AllocationResult TENANT = createPendingFinalMigrationTenant();
    /** Readiness published by the actual running context. */
    private final ApplicationAvailability availability;

    TenantStartupLifecycleIntegrationTest(ApplicationAvailability availability)
    {
        this.availability = availability;
    }

    @DynamicPropertySource
    static void platform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @Test
    void readinessRequiresAutomaticUpgradeOfExistingTenant()
    {
        JdbcTemplate jdbc = PLATFORM.jdbc();
        assertEquals(ReadinessState.ACCEPTING_TRAFFIC, availability.getReadinessState());
        assertEquals("READY", jdbc.queryForObject("SELECT migration_status FROM " + PLATFORM.schema()
            + ".cabinets WHERE id=?", String.class, TENANT.cabinetId()));
        assertEquals("12", jdbc.queryForObject("SELECT version FROM " + TENANT.schemaName()
            + ".flyway_schema_history_tenant WHERE success AND version IS NOT NULL "
            + "ORDER BY installed_rank DESC LIMIT 1", String.class));
    }

    @AfterAll
    static void cleanup()
    {
        PLATFORM.close();
    }

    private static TestSchemaAllocator.AllocationResult createPendingFinalMigrationTenant()
    {
        var cabinet = TestSchemaAllocator.allocateSchema(PLATFORM.jdbc(), PLATFORM.schema(), PLATFORM.scope(),
            TestFixtures.createUser(PLATFORM.jdbc(), PLATFORM.schema()), "11");
        PLATFORM.jdbc().update("UPDATE " + PLATFORM.schema() + ".cabinets SET migration_status='MIGRATING' WHERE id=?",
            cabinet.cabinetId());
        return cabinet;
    }
}

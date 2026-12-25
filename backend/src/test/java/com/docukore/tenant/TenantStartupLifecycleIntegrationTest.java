package com.docukore.tenant;

import com.docukore.support.SharedSpringBootTest;
import com.docukore.support.TestFixtures;
import com.docukore.support.TestSchemaAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A real application context must run startup migrations before accepting traffic, in either deployment mode. */
@Import(TenantStartupLifecycleIntegrationTest.RuntimePoolStartupProbeConfiguration.class)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantStartupLifecycleIntegrationTest extends SharedSpringBootTest
{
    /** Dedicated existing-test-database platform populated before application initialization. */
    private static final TestFixtures.OwnedPlatform PLATFORM = TestFixtures.createPlatform("startup_platform");
    /** Tenant at V11 pending the final V12 grant, present before Spring and its Flyway initializer start. */
    private static final TestSchemaAllocator.AllocationResult TENANT = createPendingFinalMigrationTenant();
    /** Readiness published by the actual running context. */
    private final ApplicationAvailability availability;
    /** Running Spring application context used to verify real component registration. */
    private final ApplicationContext context;
    /** Probe recording runtime DataSource borrows before FlywayMigrationInitializer finishes. */
    private final RuntimePoolStartupProbe poolProbe;

    TenantStartupLifecycleIntegrationTest(
        ApplicationAvailability availability,
        ApplicationContext context,
        RuntimePoolStartupProbe poolProbe)
    {
        this.availability = availability;
        this.context = context;
        this.poolProbe = poolProbe;
    }

    @DynamicPropertySource
    static void platform(DynamicPropertyRegistry registry)
    {
        registerPlatform(registry, PLATFORM);
    }

    @Test
    void readinessRequiresAutomaticUpgradeOfExistingTenantUsingSpringManagedCollaboratorWithoutRuntimeHikari()
    {
        JdbcTemplate jdbc = PLATFORM.jdbc();
        assertEquals(ReadinessState.ACCEPTING_TRAFFIC, availability.getReadinessState());
        assertTrue(context.containsBean("tenantStartupMigrations"),
            "TenantStartupMigrations must be registered as a Spring-managed bean");
        assertTrue(poolProbe.flywayInitializerCompleted.get(),
            "FlywayMigrationInitializer must complete during context startup");
        assertEquals(0, poolProbe.borrowsBeforeMigrationsCompleted.get(),
            "Privileged platform/tenant startup migrations must never borrow a runtime Hikari connection");

        assertEquals("READY", jdbc.queryForObject("SELECT migration_status FROM " + PLATFORM.schema()
            + ".cabinets WHERE id=?", String.class, TENANT.cabinetId()));
        assertEquals("12", jdbc.queryForObject("SELECT migration_version FROM " + PLATFORM.schema()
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

    /** Observes whether any caller borrows the runtime Hikari DataSource before startup migrations finish. */
    static final class RuntimePoolStartupProbe implements BeanPostProcessor
    {
        /** True once FlywayMigrationInitializer#afterPropertiesSet has completed platform + tenant migrations. */
        private final AtomicBoolean flywayInitializerCompleted = new AtomicBoolean(false);
        /** Count of runtime DataSource#getConnection calls before FlywayMigrationInitializer completes. */
        private final AtomicInteger borrowsBeforeMigrationsCompleted = new AtomicInteger(0);

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException
        {
            if (bean instanceof DataSource runtimeDataSource && "dataSource".equals(beanName))
            {
                return Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(),
                    new Class<?>[] {DataSource.class},
                    (proxy, method, args) ->
                    {
                        if ("getConnection".equals(method.getName()) && !flywayInitializerCompleted.get())
                        {
                            borrowsBeforeMigrationsCompleted.incrementAndGet();
                        }
                        try
                        {
                            return method.invoke(runtimeDataSource, args);
                        } catch (java.lang.reflect.InvocationTargetException target)
                        {
                            throw target.getTargetException();
                        }
                    });
            }
            if (bean instanceof FlywayMigrationInitializer)
            {
                flywayInitializerCompleted.set(true);
            }
            return bean;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RuntimePoolStartupProbeConfiguration
    {
        @Bean
        static RuntimePoolStartupProbe runtimePoolStartupProbe()
        {
            return new RuntimePoolStartupProbe();
        }
    }
}

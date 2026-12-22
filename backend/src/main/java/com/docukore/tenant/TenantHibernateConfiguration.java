package com.docukore.tenant;

import com.docukore.infrastructure.configuration.PlatformProperties;
import org.hibernate.cfg.MultiTenancySettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
public class TenantHibernateConfiguration
{

    /**
     * Logger for this class.
     */
    private static final Logger LOG = LoggerFactory.getLogger(TenantHibernateConfiguration.class);

    @Bean
    CabinetTenantIdentifierResolver tenantIdentifierResolver()
    {
        LOG.debug("Creating tenant identifier resolver for Hibernate multi-tenancy");
        return new CabinetTenantIdentifierResolver();
    }

    @Bean
    CabinetTenantSchemaMapper tenantSchemaMapper(JdbcTemplate platformJdbc, PlatformProperties platform)
    {
        LOG.debug("Creating tenant schema mapper - platform schema: {}",
            platform.schema());
        return new CabinetTenantSchemaMapper(platformJdbc, platform);
    }

    @Bean
    HibernatePropertiesCustomizer tenantHibernateProperties(
            CabinetTenantIdentifierResolver resolver,
            CabinetTenantSchemaMapper mapper)
    {
        LOG.debug("Creating Hibernate properties customizer with tenant overrides");
        return properties ->
        {
            properties.put(MultiTenancySettings.MULTI_TENANT_IDENTIFIER_RESOLVER, resolver);
            properties.put(MultiTenancySettings.MULTI_TENANT_SCHEMA_MAPPER, mapper);
            properties.put("hibernate.integrator_provider", (org.hibernate.jpa.boot.spi.IntegratorProvider)
                () ->
                {
                    LOG.debug("Registering TenantPersistenceGuard integrator");
                    return java.util.List.of(new TenantPersistenceGuard());
                });
            properties.put(
                org.hibernate.cfg.SessionEventSettings.AUTO_SESSION_EVENTS_LISTENER,
                TenantPersistenceGuard.Statements.class.getName());
        };
    }
}
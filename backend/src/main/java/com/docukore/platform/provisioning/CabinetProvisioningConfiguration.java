package com.docukore.platform.provisioning;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Enables cabinet provisioning capability configuration.
 * Startup migration validation enforces separate credentials; timeouts are checked again on provisioning.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CabinetProvisioningProperties.class)
public class CabinetProvisioningConfiguration
{
}

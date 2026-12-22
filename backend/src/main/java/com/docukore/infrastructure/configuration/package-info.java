/**
 * Literal installation configuration and shared Spring configuration properties.
 *
 * <p>Exposes the startup configuration loader that binds the installation {@code .env} before
 * database and Spring initialization, plus the typed {@code @ConfigurationProperties} records
 * ({@link com.docukore.infrastructure.configuration.PlatformProperties} and
 * {@link com.docukore.infrastructure.configuration.DeploymentProperties}) shared across modules.
 */
@org.springframework.modulith.NamedInterface("configuration")
package com.docukore.infrastructure.configuration;

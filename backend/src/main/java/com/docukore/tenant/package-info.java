/**
 * Multi-tenancy infrastructure and tenant context management.
 *
 * <p>Provides PostgreSQL schema-per-tenant isolation: thread-scoped {@code TenantContext},
 * platform-to-schema mapping, connection/session guards, deletion-readiness verification and
 * fallback HTTP mapping when deletion infrastructure is unavailable.
 *
 * <p>Depends only on {@code infrastructure} named interfaces ({@code configuration},
 * {@code diagnostics}, {@code web}). Cabinet authorization gateways belong to
 * {@code cabinet.access} and depend on this module rather than the reverse.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Tenant Isolation",
    allowedDependencies = {
        "infrastructure::configuration",
        "infrastructure::diagnostics",
        "infrastructure::web"
    }
)
package com.docukore.tenant;

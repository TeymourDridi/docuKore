/**
 * Cabinet access control, team permission management and authorized tenant-context gateways.
 *
 * <p>Enforces role and explicit-grant authorization for doctors and secretaries without leaking
 * tenant context. Uses {@code cabinet.membership} for platform-schema membership and permission
 * persistence, {@code tenant} for schema context and deletion readiness, {@code identity} for the
 * authenticated actor, and {@code audit} to record permission changes.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Cabinet Access",
    allowedDependencies = {
        "audit",
        "cabinet.membership",
        "identity",
        "tenant",
        "infrastructure::configuration",
        "infrastructure::diagnostics",
        "infrastructure::web"
    }
)
package com.docukore.cabinet.access;

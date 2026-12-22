/**
 * Append-only tenant audit events, trusted actor attribution and transaction-aware recording.
 *
 * <p>Resolves active member roles through the narrow {@code cabinet.membership::role-lookup}
 * interface without depending on cabinet authorization gateways or clinical feature modules.
 * Depends on {@code identity}, {@code tenant} and {@code infrastructure::diagnostics}.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Audit",
    allowedDependencies = {
        "cabinet.membership::role-lookup",
        "identity",
        "tenant",
        "infrastructure::diagnostics"
    }
)
package com.docukore.audit;

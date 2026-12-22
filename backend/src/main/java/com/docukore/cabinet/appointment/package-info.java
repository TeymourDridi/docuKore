/**
 * Tenant appointment scheduling persistence and explicit cabinet-zone temporal policy.
 *
 * <p>Independent of patient chart internals at the Java module level; coordinates with
 * {@code cabinet.access}, {@code audit}, {@code identity}, {@code tenant} and shared
 * {@code infrastructure} diagnostics and web error contracts.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Cabinet Appointment",
    allowedDependencies = {
        "audit",
        "cabinet.access",
        "identity",
        "tenant",
        "infrastructure::diagnostics",
        "infrastructure::web"
    }
)
package com.docukore.cabinet.appointment;

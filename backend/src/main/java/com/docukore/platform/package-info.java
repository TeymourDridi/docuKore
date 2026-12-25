/**
 * Platform-level database governance, cabinet registry and tenant schema provisioning.
 *
 * <p>Manages the shared platform schema, migration role verification, cabinet registration
 * persistence (internal {@code cabinet} subpackage) and recoverable tenant schema provisioning
 * (exposed through the {@code provisioning} named interface). Depends only on
 * {@code infrastructure::configuration}, {@code infrastructure::diagnostics} and {@code tenant}.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Platform",
    allowedDependencies = {
        "infrastructure::configuration",
        "infrastructure::diagnostics",
        "tenant"
    }
)
package com.docukore.platform;

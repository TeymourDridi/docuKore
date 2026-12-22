/**
 * Owner-scoped reusable prescription designs, numbering and consultation print context.
 *
 * <p>Independent of consultation and patient chart modules; consumed by {@code cabinet.consultation}
 * when building consultation prescription print payloads.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Cabinet Prescription",
    allowedDependencies = {
        "cabinet.access",
        "identity",
        "tenant",
        "infrastructure::web"
    }
)
package com.docukore.cabinet.prescription;

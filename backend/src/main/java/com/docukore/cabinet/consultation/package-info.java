/**
 * Patient consultations and their clinical content.
 *
 * <p>Owns the consultation entity, repository, projections, service, DTOs, HTTP controller and
 * consultation error advice. Collaborates with {@code cabinet.patient::chart} for patient existence,
 * parent locking and consultation deletion, and with {@code cabinet.prescription} for printable
 * prescription context.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Cabinet Consultation",
    allowedDependencies = {
        "audit",
        "cabinet.access",
        "cabinet.patient::chart",
        "cabinet.prescription",
        "identity",
        "tenant",
        "infrastructure::web"
    }
)
package com.docukore.cabinet.consultation;

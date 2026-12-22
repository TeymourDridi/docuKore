/**
 * Core patient chart module: patient identity, medical information and original documents.
 *
 * <p>Owns the {@code Patient} aggregate, creation, listing, detail reads, updates, parent-first
 * locking and permanent deletion orchestration. The {@code medical} (allergies, chronic conditions,
 * medical alerts) and {@code document} (uploads, storage, transfer, durable erasure) subpackages
 * remain internal to this module because patient deletion, locking and error translation collaborate
 * tightly across the patient chart lifecycle.
 *
 * <p>Exposes the narrow {@code chart} named interface ({@link com.docukore.cabinet.patient.PatientNotFound},
 * {@link com.docukore.cabinet.patient.PatientRecordLock},
 * {@link com.docukore.cabinet.patient.PatientDeletionService},
 * {@link com.docukore.cabinet.patient.ClinicalRecordNotFound} and
 * {@link com.docukore.cabinet.patient.document.PatientDocumentDeletionStatus}) for
 * {@code cabinet.consultation}.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Cabinet Patient",
    allowedDependencies = {
        "audit",
        "cabinet.access",
        "cabinet.membership::role-lookup",
        "identity",
        "tenant",
        "infrastructure::configuration",
        "infrastructure::diagnostics",
        "infrastructure::web"
    }
)
package com.docukore.cabinet.patient;

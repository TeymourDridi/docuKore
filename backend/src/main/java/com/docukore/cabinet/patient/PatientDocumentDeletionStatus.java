package com.docukore.cabinet.patient;

import java.util.UUID;

/**
 * Durable erasure status; only COMPLETED confirms all originals were removed.
 * @param id accepted operation identifier
 * @param patientId owning patient, retained after erasure
 * @param consultationId optional scoped consultation
 * @param targetKind PATIENT or CONSULTATION
 * @param state pending, cleaning, failed or completed lifecycle
 * @param remainingDocuments receipts not yet finalized
 * @param failureCategory optional sanitized failure
 * @param statusUrl authorized same-origin status route
 */
record PatientDocumentDeletionStatus(UUID id, UUID patientId, UUID consultationId, String targetKind,
                                     String state, long remainingDocuments, String failureCategory, String statusUrl)
{
}

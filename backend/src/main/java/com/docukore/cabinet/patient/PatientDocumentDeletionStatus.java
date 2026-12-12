package com.docukore.cabinet.patient;

import java.util.UUID;

/**
 * Durable erasure status; only COMPLETED confirms all originals were removed.
 * @param id accepted operation identifier
 * @param patientId owning patient, retained after erasure
 * @param consultationId optional scoped consultation
 * @param targetKind PATIENT, CONSULTATION or DOCUMENT; a document operation never erases a parent
 * @param state pending, cleaning, failed or completed lifecycle
 * @param remainingDocuments receipts not yet finalized
 * @param failureCategory optional sanitized failure
 * @param statusUrl authorized same-origin status route
 */
record PatientDocumentDeletionStatus(UUID id, UUID patientId, UUID consultationId, Target targetKind,
                                     String state, long remainingDocuments, String failureCategory, String statusUrl)
{
    /** The journal target, never inferred from missing child identifiers. */
    enum Target
    {
        PATIENT, CONSULTATION, DOCUMENT
    }
}

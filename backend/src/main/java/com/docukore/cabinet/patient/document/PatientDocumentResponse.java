package com.docukore.cabinet.patient.document;

import java.time.Instant;
import java.util.UUID;

/**
 * Public clinical metadata, never a storage location.
 * @param id document identifier
 * @param patientId owning patient
 * @param consultationId optional persisted consultation
 * @param originalFilename display provenance only
 * @param mediaType validated content type
 * @param fileSizeBytes actual original length
 * @param sha256 server-computed original digest
 * @param uploadedAt publication provenance
 * @param uploadedBy authenticated uploader
 * @param category clinical classification
 * @param active whether displayed in active lists
 */
record PatientDocumentResponse(UUID id, UUID patientId, UUID consultationId, String originalFilename,
                               String mediaType, long fileSizeBytes, String sha256, Instant uploadedAt,
                               UUID uploadedBy, String category, boolean active)
{
}

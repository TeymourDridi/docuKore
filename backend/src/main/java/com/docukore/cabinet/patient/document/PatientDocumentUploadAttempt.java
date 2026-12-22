package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Candidate;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.ProviderCall;

import java.util.UUID;

/** Durable immutable namespace and outstanding, possibly remote work of one physical attempt.
 * @param id one-use transfer identifier
 * @param documentId owning clinical metadata
 * @param candidate exact key and journaled scratch owner, process namespace and attempt
 * @param actor account authorized to submit this request's bytes
 * @param writerState one-use writer admission state
 * @param call unresolved outbound operation, null when no mutation is outstanding
 * @param cancelled irreversible admission and publication fence
 * @param scratchClean successful scratch removal after metadata publication
 * @param erased positive physical erasure receipt retained through parent finalization
 * @param singleDispatch whether this protocol excluded hidden outbound write retries
 * @param settlementRecovery durable progress for an ambiguous S3 mutation, not an erasure receipt
 */
record PatientDocumentUploadAttempt(UUID id, UUID documentId, Candidate candidate, UUID actor, String writerState,
                                    ProviderCall call, boolean cancelled, boolean scratchClean, boolean erased,
                                    boolean singleDispatch, String settlementRecovery)
{
    boolean guarded()
    {
        // V19/V20 writers do not participate in the stable physical guard, even if their old lock is free.
        return singleDispatch && actor != null;
    }

    boolean active()
    {
        return "ACTIVE".equals(writerState);
    }

    boolean publishedKey(PatientDocumentRepository.Stored document)
    {
        return candidate.provider() == document.receipt().provider()
            && candidate.key().equals(document.receipt().key());
    }
}

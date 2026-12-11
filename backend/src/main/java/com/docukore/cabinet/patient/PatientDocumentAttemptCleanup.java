package com.docukore.cabinet.patient;

import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.cabinet.patient.document.DocumentWriterOwnership;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** Physical cleanup for a journaled namespace. Call in an authorized tenant context, outside a transaction. */
@Component
class PatientDocumentAttemptCleanup
{
    /** Exact attempt and original metadata. */
    private final PatientDocumentAttemptRepository attempts;
    /** Durable clinical availability and ownership. */
    private final PatientDocumentRepository documents;
    /** Durable accepted operations and processing claims. */
    private final PatientDocumentDeletionRepository deletions;
    /** Serializes decisions with clinical publication and deletion acceptance. */
    private final PatientRecordLock lock;
    /** Adapter that obtains the stable physical guard before invoking a fence. */
    private final OriginalDocumentStorage storage;
    /** Identifies the scratch volume this process can inspect. */
    private final DocumentWriterOwnership ownership;
    /** Recovery never retains a database connection across a storage call. */
    private final TransactionTemplate transactions;

    PatientDocumentAttemptCleanup(PatientDocumentAttemptRepository attempts, PatientDocumentRepository documents,
        PatientDocumentDeletionRepository deletions, PatientRecordLock lock, OriginalDocumentStorage storage,
        DocumentWriterOwnership ownership, @Qualifier("transactionManager") PlatformTransactionManager manager)
    {
        this.attempts = attempts;
        this.documents = documents;
        this.deletions = deletions;
        this.lock = lock;
        this.storage = storage;
        this.ownership = ownership;
        this.transactions = new TransactionTemplate(manager);
    }

    UUID owner()
    {
        return ownership.ownerId();
    }

    OriginalDocumentStorage.Provider provider()
    {
        return storage.provider();
    }

    void recover(PatientDocumentUploadAttempt snapshot, PatientDocumentDiagnostics trace)
    {
        // This is routing, not authority to erase. Both storage paths re-read under the guard.
        var state = transactions.execute(tx -> locked(snapshot));
        trace.patient = state.document().patientId();
        trace.consultation = state.document().consultationId();
        if (state.attempt().erased() || "DELETING".equals(state.document().state()))
        {
            return;
        }
        if (state.availablePrimary())
        {
            if (!state.attempt().scratchClean())
            {
                trace.at("CLEAN_PUBLISHED_SCRATCH");
                boolean recorded = cleanPublishedScratch(snapshot);
                trace.observed("DOCUMENT_RECOVERY_CLEANUP", recorded ? "SCRATCH_CLEAN_RECORDED" : "NO_ROW_CHANGED");
            }
        } else
        {
            trace.at("ERASE_ABANDONED");
            erase(snapshot, null, null);
            trace.observed("DOCUMENT_RECOVERY_CLEANUP", "ERASURE_RECORDED");
        }
    }

    void deferUnproven(PatientDocumentUploadAttempt attempt, PatientDocumentDiagnostics trace,
        DocumentStorageException failure)
    {
        if (Boolean.TRUE.equals(transactions.execute(tx -> attempts.deferUnproven(attempt))))
        {
            trace.at("SETTLEMENT_" + attempt.call().phase());
            trace.failed("DOCUMENT_RECOVERY_REVIEW_REQUIRED", "NEEDS_MANUAL_REVIEW", failure);
        }
    }

    boolean cleanPublishedScratch(PatientDocumentUploadAttempt snapshot)
    {
        storage.cleanScratch(snapshot.candidate(), () -> transactions.executeWithoutResult(tx ->
        {
            var state = locked(snapshot);
            if (!state.availablePrimary() || state.attempt().cancelled() || state.attempt().call() != null
                || !"SETTLED".equals(state.attempt().writerState()))
            {
                throw busy();
            }
        }));
        return transactions.execute(tx -> attempts.scratchClean(snapshot.id()));
    }

    void erase(PatientDocumentUploadAttempt snapshot, PatientDocumentDeletionStatus operation, UUID claim)
    {
        storage.eraseAfterSettlement(snapshot.candidate(), () -> transactions.execute(tx ->
        {
            var state = locked(snapshot);
            var doc = state.document();
            var current = state.attempt();
            // A queued scan is not a license to probe a later step or reopen terminal review.
            if ("NEEDS_MANUAL_REVIEW".equals(current.settlementRecovery())
                || (current.call() != null && (!current.call().equals(snapshot.call())
                    || !current.settlementRecovery().equals(snapshot.settlementRecovery()))))
            {
                throw busy();
            }
            if (operation == null)
            {
                if (state.availablePrimary() || "DELETING".equals(doc.state())
                    || !attempts.cancelAbandoned(snapshot.id()))
                {
                    throw busy();
                }
            } else if (!"DELETING".equals(doc.state()) || !operation.patientId().equals(doc.patientId())
                || (operation.consultationId() != null && !operation.consultationId().equals(doc.consultationId()))
                || !state.attempt().cancelled() || !deletions.owns(operation.id(), claim))
            {
                throw busy();
            }
            if (state.attempt().erased())
            {
                throw busy();
            }
            return state.attempt().call();
        }), call -> transactions.executeWithoutResult(tx ->
        {
            // The adapter holds the verified guard; if a provider call was outstanding it has proved that exact call.
            if (call != null)
            {
                attempts.acknowledge(snapshot.id(), call, null);
            }
            if (!attempts.settleCancelled(snapshot.id()))
            {
                throw busy();
            }
        }));
        // The guard can now be released: the committed cancellation permanently excludes new admission.
        transactions.executeWithoutResult(tx ->
        {
            var state = locked(snapshot);
            if (state.availablePrimary() || !state.attempt().cancelled() || state.attempt().call() != null
                || !attempts.erased(snapshot.id()))
            {
                throw busy();
            }
            switch (state.document().state())
            {
                case "UPLOADING", "FAILED" -> documents.discard(snapshot.documentId());
                case "AVAILABLE" -> attempts.forget(snapshot.id()); // Only a replay can reach here.
                case "DELETING" ->
                {
                    // Finalization consumes the receipts and their clinical records together.
                }
                default -> throw busy();
            }
        });
    }

    private State locked(PatientDocumentUploadAttempt snapshot)
    {
        UUID patient = documents.patient(snapshot.documentId());
        lock.beforeDeletion(patient);
        var current = attempts.find(snapshot.id());
        if (!current.guarded() || !owner().equals(current.candidate().ownerId())
            || provider() != current.candidate().provider()
            || !snapshot.documentId().equals(current.documentId()) || !snapshot.candidate().equals(current.candidate()))
        {
            throw busy();
        }
        return new State(current, documents.find(patient, current.documentId()));
    }

    private static DocumentStorageException busy()
    {
        return new DocumentStorageException(DocumentStorageException.Code.WRITER_BUSY);
    }

    private record State(PatientDocumentUploadAttempt attempt, PatientDocumentRepository.Stored document)
    {
        boolean availablePrimary()
        {
            return "AVAILABLE".equals(document.state()) && attempt.publishedKey(document);
        }
    }
}

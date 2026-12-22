package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.access.AuthorizedCabinetAccessWithPermissions;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.patient.PatientDeletionRepository;
import com.docukore.cabinet.patient.PatientDeletionRepository.ClinicalRecord;
import com.docukore.cabinet.patient.PatientHasAppointments;
import com.docukore.cabinet.patient.PatientRecordLock;
import com.docukore.identity.CurrentAccount;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/** Accepted intent cleanup: external bytes outside transactions, receipts and completion audit inside final commit. */
@Service
class PatientDocumentDeletionService
{
    /** Durable accepted erasure operations. */
    private final PatientDocumentDeletionRepository deletions;
    /** Existing protected clinical cleanup. */
    private final PatientDeletionRepository clinical;
    /** Parent-first coordination. */
    private final PatientRecordLock lock;
    /** Guarded cleanup of each journaled physical namespace, including the primary. */
    private final PatientDocumentAttemptCleanup physical;
    /** Same-process reader cancellation; physical writer ownership is storage-scoped. */
    private final PatientDocumentTransferGate transfers;
    /** Durable upload-attempt ownership and cancellation fence. */
    private final PatientDocumentAttemptRepository attempts;
    /** Authenticated cabinet resolution. */
    private final CabinetAuthorizationService authorization;
    /** Current actor for explicit status/retry requests. */
    private final CurrentAccount account;
    /** Fresh deletion permission. */
    private final AuthorizedCabinetAccessWithPermissions access;
    /** Short claim and finalization boundaries. */
    private final TransactionTemplate transactions;

    PatientDocumentDeletionService(PatientDocumentDeletionRepository deletions, PatientDeletionRepository clinical,
        PatientRecordLock lock, PatientDocumentAttemptCleanup physical, PatientDocumentTransferGate transfers,
        PatientDocumentAttemptRepository attempts, CabinetAuthorizationService authorization, CurrentAccount account,
        AuthorizedCabinetAccessWithPermissions access,
        @Qualifier("tenantWriteTransactions") TransactionTemplate transactions)
    {
        this.deletions = deletions;
        this.clinical = clinical;
        this.lock = lock;
        this.physical = physical;
        this.transfers = transfers;
        this.attempts = attempts;
        this.authorization = authorization;
        this.account = account;
        this.access = access;
        this.transactions = transactions;
    }

    PatientDocumentDeletionStatus status(UUID patient, UUID operation)
    {
        UUID actor = account.requireId();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor);
        var trace = new PatientDocumentDiagnostics("READ_STATUS", cabinet, actor, patient);
        trace.operation = operation;
        return trace.observe("DOCUMENT_DELETION_REQUEST_FAILED", () -> access.executeDelete(cabinet, () ->
        {
            trace.captureTenant();
            return transactions.execute(tx -> deletions.status(patient, operation));
        }));
    }

    PatientDocumentDeletionStatus retry(UUID patient, UUID operation)
    {
        UUID actor = account.requireId();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor);
        var trace = new PatientDocumentDiagnostics("READ_RETRY_STATUS", cabinet, actor, patient);
        trace.operation = operation;
        return trace.observe("DOCUMENT_DELETION_REQUEST_FAILED", () -> access.executeDelete(cabinet, () ->
        {
            trace.captureTenant();
            return transactions.execute(tx ->
            {
                var current = deletions.status(patient, operation);
                trace.consultation = current.consultationId();
                if (!"COMPLETED".equals(current.state()))
                {
                    trace.at("REQUEST_RETRY");
                    lock.beforeDeletion(patient);
                    access.requireDelete(cabinet);
                    deletions.retry(operation);
                    trace.at("AUDIT_RETRY");
                    deletions.audit(operation, "document", operation, "UPDATE");
                }
                trace.at("READ_RETRY_STATUS");
                return deletions.status(patient, operation);
            });
        }));
    }

    void clean(PatientDocumentDeletionStatus operation)
    {
        var trace = new PatientDocumentDiagnostics("CLAIM", null, null, operation.patientId());
        trace.operation = operation.id();
        trace.consultation = operation.consultationId();
        var owner = physical.owner();
        var provider = physical.provider();
        UUID claim = trace.observe("DOCUMENT_DELETION_FAILED", () -> transactions.execute(tx ->
            deletions.claim(operation.id(), owner, provider)));
        if (claim == null)
        {
            return;
        }
        try
        {
            trace.at("SELECT_TARGETS");
            var batch = transactions.execute(tx ->
            {
                lock.beforeDeletion(operation.patientId());
                if (!deletions.owns(operation.id(), claim))
                {
                    return null;
                }
                requireNoAppointments(operation);
                return attempts.target(operation, owner, provider);
            });
            if (batch == null)
            {
                trace.observed("DOCUMENT_DELETION_CLEANUP", "CLAIM_LOST");
                return;
            }
            boolean waitingForWriter = false;
            boolean waitingForSettlement = false;
            boolean eraseFailed = false;
            for (var attempt : batch)
            {
                trace.attempt(attempt);
                trace.at("CANCEL_TRANSFERS");
                transfers.cancel(attempt.id());
                transfers.closeReaders(attempt.documentId());
                trace.at("ERASE_ATTEMPT");
                try
                {
                    physical.erase(attempt, operation, claim);
                } catch (DocumentStorageException failure)
                {
                    if (failure.code() == DocumentStorageException.Code.SETTLEMENT_UNKNOWN)
                    {
                        physical.deferUnproven(attempt, trace, failure);
                        waitingForSettlement = true;
                        continue;
                    }
                    trace.failed("DOCUMENT_ERASE_ATTEMPT_FAILED", "ERASURE_NOT_CONFIRMED", failure);
                    if (failure.code() == DocumentStorageException.Code.WRITER_BUSY)
                    {
                        waitingForWriter = true;
                    } else
                    {
                        eraseFailed = true;
                    }
                    trace.at("RECORD_INSPECTION");
                    transactions.executeWithoutResult(tx -> attempts.inspected(attempt.id()));
                }
            }
            // The final decision concerns the target, not the last attempt in the batch.
            trace.attempt = null;
            trace.document = null;
            trace.actor = null;
            trace.at("SETTLE_CLEANUP");
            String outcome;
            if (waitingForWriter || waitingForSettlement)
            {
                String reason = waitingForWriter ? "DEFERRED_WRITER_BUSY" : "DEFERRED_SETTLEMENT_UNKNOWN";
                outcome = transactions.execute(tx -> deletions.defer(operation.id(), claim))
                    ? reason : "NO_ROW_CHANGED";
            } else if (eraseFailed)
            {
                outcome = recordFailure(operation, claim);
            } else
            {
                outcome = transactions.execute(tx -> finish(operation, claim));
            }
            trace.observed("DOCUMENT_DELETION_CLEANUP", outcome);
        } catch (RuntimeException failure)
        {
            trace.failed("DOCUMENT_DELETION_FAILED", "CLEANUP_NOT_CONFIRMED", failure);
            trace.at("RECORD_CLEANUP_FAILURE");
            String outcome = trace.observe("DOCUMENT_DELETION_RECORD_FAILED", () -> recordFailure(operation, claim));
            trace.observed("DOCUMENT_DELETION_CLEANUP", outcome);
        }
    }

    private void requireNoAppointments(PatientDocumentDeletionStatus operation)
    {
        if (operation.targetKind() == PatientDocumentDeletionStatus.Target.PATIENT
            && clinical.hasAppointmentHistory(operation.patientId()))
        {
            throw new PatientHasAppointments();
        }
    }

    private String finish(PatientDocumentDeletionStatus operation, UUID claim)
    {
        lock.beforeDeletion(operation.patientId());
        if (!deletions.owns(operation.id(), claim))
        {
            return "CLAIM_LOST";
        }
        requireNoAppointments(operation);
        if (!deletions.ready(operation))
        {
            // A bounded batch, another volume, or a legacy writer can all leave work unproved.
            return deletions.defer(operation.id(), claim) ? "DEFERRED_NOT_READY" : "NO_ROW_CHANGED";
        }
        // The restricted helper consumes all target receipts and writes each document DELETE audit atomically.
        deletions.removeTargets(operation);
        switch (operation.targetKind())
        {
            case DOCUMENT ->
            {
                // Only the document and its attempts were targeted. Neither parent is modified.
            }
            case CONSULTATION ->
            {
                var deleted = clinical.deleteClinicalRecords(operation.patientId(), ClinicalRecord.CONSULTATION,
                    operation.consultationId());
                if (!deleted.isEmpty())
                {
                    deletions.audit(operation.id(), "consultation", operation.consultationId(), "DELETE");
                }
            }
            case PATIENT ->
            {
                for (ClinicalRecord record : ClinicalRecord.values())
                {
                    for (UUID removed : clinical.deleteClinicalRecords(operation.patientId(), record, null))
                    {
                        deletions.audit(operation.id(), record.auditType(), removed, "DELETE");
                    }
                }
                clinical.deletePatient(operation.patientId());
                deletions.audit(operation.id(), "patient", operation.patientId(), "DELETE");
                deletions.completeChildren(operation.patientId());
            }
        }
        if (!deletions.complete(operation.id(), claim))
        {
            // Never commit the metadata removal or DELETE audit without the completed journal receipt.
            throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
        }
        return "COMPLETED";
    }

    private String recordFailure(PatientDocumentDeletionStatus operation, UUID claim)
    {
        return transactions.execute(tx ->
        {
            if (!deletions.owns(operation.id(), claim))
            {
                return "CLAIM_LOST";
            }
            // Acceptance already fenced admission. Check every target, not just this volume's bounded batch.
            if (attempts.hasUnsettledWriter(operation))
            {
                return deletions.defer(operation.id(), claim) ? "DEFERRED_UNSETTLED_WRITER" : "NO_ROW_CHANGED";
            }
            boolean changed = deletions.failed(operation.id(), claim);
            deletions.audit(operation.id(), "document", operation.id(), "UPDATE");
            return changed ? "FAILED_RETRYABLE" : "NO_ROW_CHANGED";
        });
    }
}

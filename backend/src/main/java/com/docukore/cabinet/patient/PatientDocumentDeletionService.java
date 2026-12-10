package com.docukore.cabinet.patient;

import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.patient.PatientDeletionRepository.ClinicalRecord;
import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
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
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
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
        this.transactions = new TransactionTemplate(transactionManager);
    }

    PatientDocumentDeletionStatus status(UUID patient, UUID operation)
    {
        UUID cabinet = authorization.requireSoleAvailableCabinet(account.requireId());
        return access.executeDelete(cabinet, () -> transactions.execute(tx -> deletions.status(patient, operation)));
    }

    PatientDocumentDeletionStatus retry(UUID patient, UUID operation)
    {
        UUID cabinet = authorization.requireSoleAvailableCabinet(account.requireId());
        return access.executeDelete(cabinet, () -> transactions.execute(tx ->
        {
            var current = deletions.status(patient, operation);
            if (!"COMPLETED".equals(current.state()))
            {
                lock.beforeDeletion(patient);
                access.requireDelete(cabinet);
                deletions.retry(operation);
                deletions.audit(operation, "document", operation, "UPDATE");
            }
            return deletions.status(patient, operation);
        }));
    }

    void clean(PatientDocumentDeletionStatus operation)
    {
        UUID claim = transactions.execute(tx -> deletions.claim(operation.id()));
        if (claim == null)
        {
            return;
        }
        try
        {
            var batch = transactions.execute(tx ->
            {
                lock.beforeDeletion(operation.patientId());
                if (!deletions.owns(operation.id(), claim))
                {
                    return null;
                }
                requireNoAppointments(operation);
                return attempts.target(operation, physical.owner());
            });
            if (batch == null)
            {
                return;
            }
            boolean waitingForWriter = false;
            boolean eraseFailed = false;
            for (var attempt : batch)
            {
                transfers.cancel(attempt.id());
                transfers.closeReaders(attempt.documentId());
                try
                {
                    physical.erase(attempt, operation, claim);
                } catch (DocumentStorageException failure)
                {
                    if (failure.code() == DocumentStorageException.Code.WRITER_BUSY)
                    {
                        waitingForWriter = true;
                    } else
                    {
                        eraseFailed = true;
                    }
                    transactions.executeWithoutResult(tx -> attempts.inspected(attempt.id()));
                }
            }
            // An erase failure on a sibling must not hide a writer whose operation could still produce bytes.
            if (waitingForWriter)
            {
                transactions.executeWithoutResult(tx -> deletions.defer(operation.id(), claim));
            } else if (eraseFailed)
            {
                recordFailure(operation, claim);
            } else
            {
                transactions.executeWithoutResult(tx -> finish(operation, claim));
            }
        } catch (RuntimeException failure)
        {
            recordFailure(operation, claim);
        }
    }

    private void requireNoAppointments(PatientDocumentDeletionStatus operation)
    {
        if (operation.consultationId() == null && clinical.hasAppointmentHistory(operation.patientId()))
        {
            throw new PatientDeletionService.HasAppointments();
        }
    }

    private void finish(PatientDocumentDeletionStatus operation, UUID claim)
    {
        lock.beforeDeletion(operation.patientId());
        if (!deletions.owns(operation.id(), claim))
        {
            return;
        }
        requireNoAppointments(operation);
        if (!deletions.ready(operation))
        {
            // A bounded batch, another volume, or a legacy writer can all leave work unproved.
            deletions.defer(operation.id(), claim);
            return;
        }
        // The restricted helper consumes all target receipts and writes each document DELETE audit atomically.
        deletions.removeTargets(operation);
        if (operation.consultationId() == null)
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
        } else
        {
            var deleted = clinical.deleteClinicalRecords(operation.patientId(), ClinicalRecord.CONSULTATION,
                operation.consultationId());
            if (!deleted.isEmpty())
            {
                deletions.audit(operation.id(), "consultation", operation.consultationId(), "DELETE");
            }
        }
        deletions.complete(operation.id(), claim);
    }

    private void recordFailure(PatientDocumentDeletionStatus operation, UUID claim)
    {
        transactions.executeWithoutResult(tx ->
        {
            if (!deletions.owns(operation.id(), claim))
            {
                return;
            }
            // Acceptance already fenced admission. Check every target, not just this volume's bounded batch.
            if (attempts.hasUnsettledWriter(operation))
            {
                deletions.defer(operation.id(), claim);
                return;
            }
            deletions.failed(operation.id(), claim);
            deletions.audit(operation.id(), "document", operation.id(), "UPDATE");
        });
    }
}

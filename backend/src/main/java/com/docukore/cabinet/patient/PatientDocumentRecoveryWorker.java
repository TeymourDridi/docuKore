package com.docukore.cabinet.patient;

import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.tenant.DocumentRecoveryTenantAccess;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/** Restart recovery selects a bounded owner-specific batch. Only a guarded re-read can authorize cleanup. */
@Component
@EnableScheduling
class PatientDocumentRecoveryWorker
{
    /** Trusted tenant discovery, never frontend-supplied. */
    private final DocumentRecoveryTenantAccess tenants;
    /** Accepted deletion lifecycle. */
    private final PatientDocumentDeletionRepository deletions;
    /** Accepted erasure coordinator. */
    private final PatientDocumentDeletionService cleanup;
    /** Durable physical attempt journal. */
    private final PatientDocumentAttemptRepository attempts;
    /** Shared guarded recovery for the local scratch volume. */
    private final PatientDocumentAttemptCleanup physical;
    /** Short recovery database operations. */
    private final TransactionTemplate transactions;

    PatientDocumentRecoveryWorker(DocumentRecoveryTenantAccess tenants, PatientDocumentDeletionRepository deletions,
        PatientDocumentDeletionService cleanup, PatientDocumentAttemptRepository attempts,
        PatientDocumentAttemptCleanup physical, @Qualifier("transactionManager") PlatformTransactionManager manager)
    {
        this.tenants = tenants;
        this.deletions = deletions;
        this.cleanup = cleanup;
        this.attempts = attempts;
        this.physical = physical;
        this.transactions = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    void recover()
    {
        List<UUID> cabinets;
        try
        {
            cabinets = tenants.readyCabinets();
        } catch (RuntimeException failure)
        {
            // The next scheduled scan still runs; never hand raw driver text to Spring's scheduler logger.
            new PatientDocumentDiagnostics("DISCOVERY", null, null, null)
                .failed("DOCUMENT_RECOVERY_SCAN_FAILED", "RETRY_ELIGIBLE", failure);
            return;
        }
        for (var cabinet : cabinets)
        {
            var trace = new PatientDocumentDiagnostics("TENANT_ACCESS", cabinet, null, null);
            try
            {
                tenants.execute(cabinet, () ->
                {
                    recoverTenant(trace);
                    return null;
                });
            } catch (RuntimeException failure)
            {
                trace.failed("DOCUMENT_RECOVERY_TENANT_FAILED", "RETRY_ELIGIBLE", failure);
            }
        }
    }

    void recoverTenant()
    {
        recoverTenant(new PatientDocumentDiagnostics("TENANT_ACCESS", null, null, null));
    }

    private void recoverTenant(PatientDocumentDiagnostics scan)
    {
        scan.at("SELECT_DELETIONS");
        var owner = physical.owner();
        var provider = physical.provider();
        var due = transactions.execute(tx -> deletions.due(owner, provider));
        for (var operation : due)
        {
            scan.at("CLEAN_DELETION");
            scan.operation = operation.id();
            scan.patient = operation.patientId();
            scan.consultation = operation.consultationId();
            cleanup.clean(operation);
        }
        scan.operation = null;
        scan.patient = null;
        scan.consultation = null;
        scan.at("SELECT_ATTEMPTS");
        var pending = transactions.execute(tx -> attempts.due(owner, provider));
        for (var attempt : pending)
        {
            var trace = new PatientDocumentDiagnostics("PROBE_ATTEMPT", scan.cabinet, null, null);
            trace.attempt(attempt);
            try
            {
                physical.recover(attempt, trace);
            } catch (RuntimeException failure)
            {
                if (failure instanceof DocumentStorageException storage
                    && storage.code() == DocumentStorageException.Code.SETTLEMENT_UNKNOWN)
                {
                    physical.deferUnproven(attempt, trace, storage);
                } else
                {
                    trace.failed("DOCUMENT_RECOVERY_ATTEMPT_FAILED", "RETRY_ELIGIBLE", failure);
                }
            }
        }
    }
}

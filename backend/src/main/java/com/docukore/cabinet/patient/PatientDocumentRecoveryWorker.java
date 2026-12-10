package com.docukore.cabinet.patient;

import com.docukore.tenant.DocumentRecoveryTenantAccess;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
        for (var cabinet : tenants.readyCabinets())
        {
            try
            {
                tenants.execute(cabinet, () ->
                {
                    recoverTenant();
                    return null;
                });
            } catch (RuntimeException ignored)
            {
                // A failed tenant remains eligible for a later bounded retry.
            }
        }
    }

    void recoverTenant()
    {
        var owner = physical.owner();
        var due = transactions.execute(tx -> deletions.due(owner));
        for (var operation : due)
        {
            cleanup.clean(operation);
        }
        var pending = transactions.execute(tx -> attempts.due(owner));
        for (var attempt : pending)
        {
            try
            {
                physical.recover(attempt);
            } catch (RuntimeException ignored)
            {
                // The scan moved the next probe, not the reservation deadline or erasure receipt.
            }
        }
    }
}

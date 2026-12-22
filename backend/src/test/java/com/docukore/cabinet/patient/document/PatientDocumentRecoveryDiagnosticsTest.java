package com.docukore.cabinet.patient.document;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.AuthorizedCabinetAccessWithPermissions;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.cabinet.patient.document.DocumentTransferObserver;
import com.docukore.cabinet.patient.document.DocumentWriterOwnership;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Candidate;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Provider;
import com.docukore.cabinet.patient.document.StagedOriginal;
import com.docukore.cabinet.patient.PatientDeletionRepository;
import com.docukore.cabinet.patient.PatientRecordLock;
import com.docukore.identity.CurrentAccount;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.tenant.DocumentRecoveryTenantAccess;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.util.function.Supplier;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Failure-only observations must never grant admission, settle a call, replace a failure or stop a later retry. */
class PatientDocumentRecoveryDiagnosticsTest
{
    private final UUID patient = UUID.randomUUID();
    private final UUID cabinet = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID document = UUID.randomUUID();
    private final UUID attempt = UUID.randomUUID();
    private final PatientDocumentAttemptRepository attempts = mock(PatientDocumentAttemptRepository.class);
    private final PatientDocumentAttemptCleanup physical = mock(PatientDocumentAttemptCleanup.class);
    private final PatientDocumentDeletionRepository deletions = mock(PatientDocumentDeletionRepository.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final TransactionTemplate transactions = new TransactionTemplate(manager);

    @Test
    void admittedStageAndFailedSchedulingHintAreDistinctAndTheOriginalWins()
    {
        var row = attempt(attempt);
        var fixture = new Upload(row);
        var original = new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE);
        when(fixture.storage.stage(any(), eq(row.candidate()), eq(12L), any())).thenAnswer(call ->
        {
            call.<DocumentTransferObserver>getArgument(3).before("STAGE", null);
            throw original;
        });
        doThrow(new IllegalStateException("fictional-hint-secret")).when(attempts).uncertain(attempt);
        try (var logs = AuditFailureLogCapture.open())
        {
            var failure = assertThrows(DocumentStorageException.class, fixture::upload);
            assertSame(original, failure);
            var stage = logs.event(null, "DOCUMENT_UPLOAD_FAILED", "stage=STAGE", "outcome=HINT_FAILED",
                "cabinetId=" + cabinet, "patientId=" + patient, "actorId=" + actor, "documentId=" + document,
                "attemptId=" + attempt, "UNAVAILABLE");
            var hint = logs.event(null, "DOCUMENT_RECOVERY_HINT_FAILED", "stage=MARK_UNCERTAIN", "attemptId=" + attempt,
                "IllegalStateException");
            assertNull(stage.getThrowableProxy());
            assertNull(hint.getThrowableProxy());
            assertFalse(hint.getFormattedMessage().contains("fictional-hint-secret"));
        }
        verify(attempts).uncertain(attempt);
        verify(attempts, never()).settle(attempt);
        verifyNoInteractions(physical, fixture.audit);
    }

    @Test
    void writerThatNeverActivatedCannotScheduleRecoveryForTheRealWriter()
    {
        var row = attempt(attempt);
        var fixture = new Upload(row);
        when(attempts.activate(attempt, row.candidate().instanceId())).thenReturn(false);
        when(fixture.storage.stage(any(), eq(row.candidate()), eq(12L), any())).thenAnswer(call ->
        {
            call.<DocumentTransferObserver>getArgument(3).before("STAGE", null);
            throw new AssertionError("Unadmitted writer staged bytes");
        });
        try (var logs = AuditFailureLogCapture.open())
        {
            var failure = assertThrows(PatientDocumentFailure.class, fixture::upload);
            assertEquals("DOCUMENT_UPLOAD_PENDING", failure.code());
            logs.event(null, "DOCUMENT_UPLOAD_FAILED", "stage=ACTIVATE_WRITER", "outcome=NOT_ADMITTED",
                "attemptId=" + attempt);
        }
        verify(attempts, never()).uncertain(attempt);
        verify(attempts, never()).settle(attempt);
        verifyNoInteractions(physical, fixture.audit);
    }

    @Test
    void scratchFailureAfterPublicationDoesNotImplyThatPublicationRolledBack()
    {
        var row = attempt(attempt);
        var fixture = new Upload(row);
        var active = new PatientDocumentUploadAttempt(attempt, document, row.candidate(), actor, "ACTIVE", null,
            false, false, false, true, "UNTRIED");
        when(attempts.find(attempt)).thenReturn(row, active);
        var staged = mock(StagedOriginal.class);
        when(fixture.storage.stage(any(), eq(row.candidate()), eq(12L), any())).thenAnswer(call ->
        {
            call.<DocumentTransferObserver>getArgument(3).before("STAGE", null);
            return staged;
        });
        when(staged.size()).thenReturn(12L);
        when(staged.mediaType()).thenReturn("application/pdf");
        when(staged.sha256()).thenReturn("fictional-digest");
        var receipt = row.candidate().receipt();
        when(fixture.stored.declaredType()).thenReturn("application/pdf");
        when(fixture.stored.id()).thenReturn(document);
        when(fixture.stored.receipt()).thenReturn(receipt);
        when(fixture.storage.publish(row.candidate(), staged)).thenReturn(receipt);
        when(attempts.settle(attempt)).thenReturn(true);
        when(fixture.documents.candidate(document, "AVAILABLE", "application/pdf", 12L, "fictional-digest",
            receipt, null)).thenReturn(true);
        var original = new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE);
        when(physical.cleanPublishedScratch(row)).thenThrow(original);
        try (var logs = AuditFailureLogCapture.open())
        {
            assertSame(original, assertThrows(DocumentStorageException.class, fixture::upload));
            logs.event(null, "DOCUMENT_UPLOAD_FAILED", "stage=CLEAN_PUBLISHED_SCRATCH", "outcome=HINT_NO_ROW_CHANGED",
                "publication=AVAILABLE_COMMITTED", "documentId=" + document, "attemptId=" + attempt);
        }
        verify(attempts).settle(attempt);
        verify(fixture.audit).recordEvent(cabinet, "document", document, "CREATE", null);
        verify(physical, never()).erase(row, null, null);
    }

    @Test
    void discoveryFailureStopsOnlyThisScanAndDoesNotEscapeToTheSchedulerLogger()
    {
        var tenants = mock(DocumentRecoveryTenantAccess.class);
        when(tenants.readyCabinets()).thenThrow(new IllegalStateException("fictional-discovery-credential"))
            .thenReturn(List.of());
        var worker = new PatientDocumentRecoveryWorker(tenants, deletions, mock(PatientDocumentDeletionService.class),
            attempts, physical, transactions);
        try (var logs = AuditFailureLogCapture.open())
        {
            worker.recover();
            worker.recover();
            var event = logs.event(null, "DOCUMENT_RECOVERY_SCAN_FAILED", "stage=DISCOVERY", "outcome=RETRY_ELIGIBLE",
                "IllegalStateException");
            assertFalse(event.getFormattedMessage().contains("fictional-discovery-credential"));
            assertNull(event.getThrowableProxy());
        }
        verifyNoInteractions(deletions, attempts, physical);
    }

    @Test
    void failedTenantAndFailedAttemptDoNotStopTheNextTenantOrAttempt()
    {
        var tenants = mock(DocumentRecoveryTenantAccess.class);
        var cleanup = mock(PatientDocumentDeletionService.class);
        var unavailable = UUID.randomUUID();
        var first = attempt(attempt);
        var later = attempt(UUID.randomUUID());
        when(tenants.readyCabinets()).thenReturn(List.of(unavailable, cabinet));
        when(tenants.execute(eq(unavailable), any())).thenThrow(new IllegalStateException("fictional-private-path"));
        when(tenants.execute(eq(cabinet), any())).thenAnswer(c -> c.<Supplier<?>>getArgument(1).get());
        when(manager.getTransaction(any())).thenAnswer(c -> new SimpleTransactionStatus());
        when(physical.owner()).thenReturn(owner);
        when(physical.provider()).thenReturn(Provider.FILESYSTEM);
        when(deletions.due(owner, Provider.FILESYSTEM)).thenReturn(List.of());
        when(attempts.due(owner, Provider.FILESYSTEM)).thenReturn(List.of(first, later));
        doThrow(new DocumentStorageException(DocumentStorageException.Code.WRITER_BUSY))
            .when(physical).recover(eq(first), any());
        var worker = new PatientDocumentRecoveryWorker(tenants, deletions, cleanup, attempts, physical, transactions);
        try (var logs = AuditFailureLogCapture.open())
        {
            worker.recover();
            var tenant = logs.event(null, "DOCUMENT_RECOVERY_TENANT_FAILED", "cabinetId=" + unavailable,
                "stage=TENANT_ACCESS", "outcome=RETRY_ELIGIBLE");
            var retry = logs.event(null, "DOCUMENT_RECOVERY_ATTEMPT_FAILED", "cabinetId=" + cabinet,
                "documentId=" + document, "attemptId=" + attempt, "actorId=" + actor, "WRITER_BUSY",
                "outcome=RETRY_ELIGIBLE");
            assertFalse(tenant.getFormattedMessage().contains("fictional-private-path"));
            assertNull(retry.getThrowableProxy());
        }
        verify(physical).recover(eq(later), any());
    }

    @Test
    void manualDeletionRetryKeepsTheRequestActorAndDoesNotAuditAnUnrecordedRetry()
    {
        var auth = mock(CabinetAuthorizationService.class);
        var account = mock(CurrentAccount.class);
        var access = mock(AuthorizedCabinetAccessWithPermissions.class);
        var operation = new PatientDocumentDeletionStatus(UUID.randomUUID(), patient, UUID.randomUUID(),
            PatientDocumentDeletionStatus.Target.CONSULTATION, "FAILED", 1, "STORAGE", "fictional-private-url");
        when(account.requireId()).thenReturn(actor);
        when(auth.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
        when(access.executeDelete(eq(cabinet), any())).thenAnswer(c -> c.<Supplier<?>>getArgument(1).get());
        when(manager.getTransaction(any())).thenAnswer(c -> new SimpleTransactionStatus());
        when(deletions.status(patient, operation.id())).thenReturn(operation);
        var original = new IllegalStateException("fictional-deletion-secret");
        doThrow(original).when(deletions).retry(operation.id());
        var service = new PatientDocumentDeletionService(deletions, mock(PatientDeletionRepository.class),
            mock(PatientRecordLock.class), physical, new PatientDocumentTransferGate(), attempts, auth, account,
            access, transactions);
        try (var logs = AuditFailureLogCapture.open())
        {
            assertSame(original, assertThrows(IllegalStateException.class,
                () -> service.retry(patient, operation.id())));
            var event = logs.event(null, "DOCUMENT_DELETION_REQUEST_FAILED", "stage=REQUEST_RETRY", "actorId=" + actor,
                "patientId=" + patient, "consultationId=" + operation.consultationId(),
                "operationId=" + operation.id());
            assertFalse(event.getFormattedMessage().contains(original.getMessage()));
            assertNull(event.getThrowableProxy());
        }
        verify(deletions, never()).audit(operation.id(), "document", operation.id(), "UPDATE");
        verifyNoInteractions(physical);
    }

    @Test
    void unknownSettlementDefersDeletionWithoutReportingAnActiveWriter()
    {
        var row = attempt(attempt);
        var operation = new PatientDocumentDeletionStatus(UUID.randomUUID(), patient, null,
            PatientDocumentDeletionStatus.Target.PATIENT, "PENDING", 1, null, "fictional-private-url");
        var claim = UUID.randomUUID();
        when(manager.getTransaction(any())).thenAnswer(c -> new SimpleTransactionStatus());
        when(physical.owner()).thenReturn(owner);
        when(physical.provider()).thenReturn(Provider.S3);
        when(deletions.claim(operation.id(), owner, Provider.S3)).thenReturn(claim);
        when(deletions.owns(operation.id(), claim)).thenReturn(true);
        when(attempts.target(operation, owner, Provider.S3)).thenReturn(List.of(row));
        var failure = new DocumentStorageException(DocumentStorageException.Code.SETTLEMENT_UNKNOWN);
        doThrow(failure).when(physical).erase(row, operation, claim);
        when(deletions.defer(operation.id(), claim)).thenReturn(true);
        var service = new PatientDocumentDeletionService(deletions, mock(PatientDeletionRepository.class),
            mock(PatientRecordLock.class), physical, new PatientDocumentTransferGate(), attempts,
            mock(CabinetAuthorizationService.class), mock(CurrentAccount.class),
            mock(AuthorizedCabinetAccessWithPermissions.class), transactions);
        try (var logs = AuditFailureLogCapture.open())
        {
            service.clean(operation);
            logs.event(null, "DOCUMENT_DELETION_CLEANUP", "operationId=" + operation.id(),
                "outcome=DEFERRED_SETTLEMENT_UNKNOWN");
            assertEquals(0, logs.warningsForAttempt(attempt));
        }
        verify(physical).deferUnproven(eq(row), any(), eq(failure));
        verify(attempts, never()).inspected(attempt);
        verify(deletions, never()).complete(operation.id(), claim);
    }

    @Test
    void failedEraseRemainsDeferredForAnUnsettledWriterAndNeverReportsCompletion()
    {
        var row = attempt(attempt);
        var claim = UUID.randomUUID();
        var operation = new PatientDocumentDeletionStatus(UUID.randomUUID(), patient, null,
            PatientDocumentDeletionStatus.Target.PATIENT, "PENDING", 1, null, "fictional-private-url");
        when(manager.getTransaction(any())).thenAnswer(c -> new SimpleTransactionStatus());
        when(deletions.claim(operation.id(), owner, Provider.S3)).thenReturn(claim);
        when(deletions.owns(operation.id(), claim)).thenReturn(true);
        when(physical.owner()).thenReturn(owner);
        when(physical.provider()).thenReturn(Provider.S3);
        when(attempts.target(operation, owner, Provider.S3)).thenReturn(List.of(row));
        doThrow(new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE))
            .when(physical).erase(row, operation, claim);
        when(attempts.hasUnsettledWriter(operation)).thenReturn(true);
        when(deletions.defer(operation.id(), claim)).thenReturn(true);
        var service = new PatientDocumentDeletionService(deletions, mock(PatientDeletionRepository.class),
            mock(PatientRecordLock.class), physical, new PatientDocumentTransferGate(), attempts,
            mock(CabinetAuthorizationService.class), mock(CurrentAccount.class),
            mock(AuthorizedCabinetAccessWithPermissions.class), transactions);
        try (var logs = AuditFailureLogCapture.open())
        {
            service.clean(operation);
            var failed = logs.event(null, "DOCUMENT_ERASE_ATTEMPT_FAILED", "attemptId=" + attempt,
                "documentId=" + document, "operationId=" + operation.id(), "UNAVAILABLE");
            assertFalse(failed.getFormattedMessage().contains(operation.statusUrl()));
            logs.event(null, "DOCUMENT_DELETION_CLEANUP", "operationId=" + operation.id(),
                "outcome=DEFERRED_UNSETTLED_WRITER");
        }
        verify(attempts).inspected(attempt);
        verify(deletions, never()).failed(operation.id(), claim);
        verify(deletions, never()).complete(operation.id(), claim);
    }

    private final class Upload
    {
        private final PatientDocumentRepository documents = mock(PatientDocumentRepository.class);
        private final PatientDocumentRepository.Stored stored = mock(PatientDocumentRepository.Stored.class);
        private final OriginalDocumentStorage storage = mock(OriginalDocumentStorage.class);
        private final AuditService audit = mock(AuditService.class);
        private final PatientDocumentUploadService service;

        private Upload(PatientDocumentUploadAttempt row)
        {
            var auth = mock(CabinetAuthorizationService.class);
            var account = mock(CurrentAccount.class);
            var access = mock(AuthorizedCabinetAccessWithPermissions.class);
            var ownership = mock(DocumentWriterOwnership.class);
            when(account.requireId()).thenReturn(actor);
            when(auth.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
            when(access.executeWrite(eq(cabinet), any())).thenAnswer(c -> c.<Supplier<?>>getArgument(1).get());
            when(manager.getTransaction(any())).thenAnswer(c -> new SimpleTransactionStatus());
            when(ownership.ownerId()).thenReturn(owner);
            when(ownership.instanceId()).thenReturn(row.candidate().instanceId());
            when(attempts.find(attempt)).thenReturn(row);
            when(attempts.activate(attempt, row.candidate().instanceId())).thenReturn(true);
            when(documents.find(patient, document)).thenReturn(stored);
            when(stored.declaredSize()).thenReturn(12L);
            service = new PatientDocumentUploadService(auth, account, access, documents, attempts,
                mock(PatientRecordLock.class), storage, audit, ownership, new PatientDocumentTransferGate(),
                physical, transactions);
        }

        private void upload()
        {
            service.upload(patient, attempt, "application/octet-stream", 12L, InputStream.nullInputStream());
        }
    }

    private PatientDocumentUploadAttempt attempt(UUID id)
    {
        var candidate = new Candidate(Provider.S3, "fictional-private-key/" + id, id, owner, UUID.randomUUID());
        return new PatientDocumentUploadAttempt(id, document, candidate, actor, "RESERVED", null,
            false, false, false, true, "UNTRIED");
    }
}

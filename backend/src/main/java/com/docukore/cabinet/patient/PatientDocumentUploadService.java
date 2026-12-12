package com.docukore.cabinet.patient;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.patient.document.DocumentTransferObserver;
import com.docukore.cabinet.patient.document.DocumentWriterOwnership;
import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.ProviderCall;
import com.docukore.cabinet.patient.document.StagedOriginal;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Reservation-first orchestration; physical transfers and provider completion never retain a database connection. */
@Service
class PatientDocumentUploadService
{
    /** Authenticated cabinet resolver. */
    private final CabinetAuthorizationService authorization;
    /** Authenticated actor context. */
    private final CurrentAccount account;
    /** Fresh tenant authorization. */
    private final AuthorizedCabinetAccessWithPermissions access;
    /** Patient document metadata boundary. */
    private final PatientDocumentRepository documents;
    /** Durable attempt journal. */
    private final PatientDocumentAttemptRepository attempts;
    /** Parent-first admission fence. */
    private final PatientRecordLock lock;
    /** Private physical storage adapter. */
    private final OriginalDocumentStorage storage;
    /** Clinical audit boundary. */
    private final AuditService audit;
    /** Short metadata transaction template. */
    private final TransactionTemplate transactions;
    /** Installation scratch identity and actual process instance. */
    private final DocumentWriterOwnership ownership;
    /** Bounds physical transfers, not database work or original length. */
    private final PatientDocumentTransferGate transfers;
    /** Shared guarded closure for original scratch and disposable replay attempts. */
    private final PatientDocumentAttemptCleanup cleanup;

    PatientDocumentUploadService(CabinetAuthorizationService authorization, CurrentAccount account,
        AuthorizedCabinetAccessWithPermissions access, PatientDocumentRepository documents,
        PatientDocumentAttemptRepository attempts, PatientRecordLock lock, OriginalDocumentStorage storage,
        AuditService audit, DocumentWriterOwnership ownership, PatientDocumentTransferGate transfers,
        PatientDocumentAttemptCleanup cleanup, @Qualifier("transactionManager") PlatformTransactionManager manager)
    {
        this.authorization = authorization;
        this.account = account;
        this.access = access;
        this.documents = documents;
        this.attempts = attempts;
        this.lock = lock;
        this.storage = storage;
        this.audit = audit;
        this.ownership = ownership;
        this.transfers = transfers;
        this.cleanup = cleanup;
        this.transactions = new TransactionTemplate(manager);
    }

    Reservation reserve(UUID patient, ReservationRequest request)
    {
        if (request == null || request.requestId() == null || request.category() == null)
        {
            throw new PatientDocumentFailure("INVALID_INPUT", 400);
        }
        String name = filename(request.originalFilename());
        String type = validateReservation(name, request.declaredMediaType(), request.declaredSizeBytes());
        PatientDocumentService.category(request.category());
        UUID actor = account.requireId();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor);
        var trace = new PatientDocumentDiagnostics("RESERVE", cabinet, actor, patient);
        trace.reservation = request.requestId();
        trace.consultation = request.consultationId();
        return trace.observe("DOCUMENT_RESERVATION_FAILED", () -> write(cabinet, trace, () ->
        {
            lock.beforeDeletion(patient);
            lock.requireNoPendingDeletion(patient, request.consultationId());
            documents.requireWritable(patient, request.consultationId());
            var existing = documents.request(request.requestId());
            UUID documentId = existing == null ? UUID.randomUUID() : existing.id();
            trace.document = documentId;
            if (existing != null)
            {
                if (!existing.patientId().equals(patient)
                    || !Objects.equals(existing.consultationId(), request.consultationId())
                    || !existing.filename().equals(name) || !existing.declaredType().equals(type)
                    || !Objects.equals(existing.declaredSize(), request.declaredSizeBytes())
                    || !Objects.equals(existing.category(), request.category()))
                {
                    throw new PatientDocumentFailure("DOCUMENT_REPLAY_CONFLICT", 409);
                }
                existing.requireNotDeleting();
                var reserved = attempts.reservation(documentId, actor);
                if (reserved != null)
                {
                    return new Reservation(reserved.id(), documentId);
                }
                if (!"AVAILABLE".equals(existing.state()))
                {
                    throw pending();
                }
            }
            UUID attemptId = UUID.randomUUID();
            trace.attempt = attemptId;
            trace.at("PREPARE_CANDIDATE");
            var candidate = storage.prepare(cabinet, attemptId);
            candidate.requireAttemptKey();
            if (!attemptId.equals(candidate.attemptId()) || !ownership.ownerId().equals(candidate.ownerId()))
            {
                throw new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE);
            }
            if (existing == null)
            {
                trace.at("INSERT_DOCUMENT");
                documents.insert(documentId, patient, request.consultationId(), request.requestId(), name, type,
                    request.declaredSizeBytes(), request.category(), actor, candidate);
            }
            trace.at("INSERT_ATTEMPT");
            attempts.insert(documentId, candidate, actor);
            return new Reservation(attemptId, documentId);
        }));
    }

    Uploaded upload(UUID patient, UUID uploadId, String contentType, Long contentLength, InputStream input)
    {
        if (input == null || (contentLength != null && contentLength <= 0)
            || !"application/octet-stream".equals(contentType))
        {
            throw new PatientDocumentFailure("INVALID_INPUT", 400);
        }
        UUID actor = account.requireId();
        UUID cabinet = authorization.requireSoleAvailableCabinet(actor);
        var trace = new PatientDocumentDiagnostics("LOAD_ATTEMPT", cabinet, actor, patient);
        trace.attempt = uploadId;
        return trace.observe("DOCUMENT_UPLOAD_FAILED", () -> transfer(trace, cabinet, actor, patient, uploadId,
            contentLength, input));
    }

    private Uploaded transfer(PatientDocumentDiagnostics trace, UUID cabinet, UUID actor, UUID patient, UUID uploadId,
        Long contentLength, InputStream input)
    {
        var attempt = write(cabinet, trace, () ->
        {
            var found = attempts.find(uploadId);
            if (!actor.equals(found.actor()))
            {
                throw new PatientDocumentFailure("DOCUMENT_UPLOAD_NOT_FOUND", 404);
            }
            trace.attempt(found);
            var stored = writable(patient, found);
            trace.consultation = stored.consultationId();
            if (!found.guarded() || !ownership.ownerId().equals(found.candidate().ownerId())
                || found.cancelled() || !"RESERVED".equals(found.writerState()))
            {
                throw pending();
            }
            return new Transfer(found, stored);
        });
        trace.at("ADMIT_WRITER");
        try (var writer = transfers.admit(uploadId))
        {
            var observer = new UploadJournal(cabinet, patient, attempt.row(), writer, trace);
            trace.at("STAGE");
            try
            {
                Uploaded result;
                try (var staged = storage.stage(input, attempt.row().candidate(), attempt.document().declaredSize(),
                    observer))
                {
                    trace.at("VALIDATE_STAGED");
                    if (contentLength != null && contentLength != staged.size())
                    {
                        throw new PatientDocumentFailure("DOCUMENT_LENGTH_MISMATCH", 400);
                    }
                    if (!attempt.document().declaredType().equals(staged.mediaType()))
                    {
                        throw new PatientDocumentFailure("DOCUMENT_TYPE_UNSUPPORTED", 415);
                    }
                    result = publish(cabinet, patient, attempt, staged, trace);
                    // publish returned through the short transaction; later scratch errors cannot undo it.
                    trace.publication = result.replay() ? "REPLAY_VERIFIED" : "AVAILABLE_COMMITTED";
                    trace.at("CLOSE_STAGED");
                }
                trace.at(result.replay() ? "ERASE_REPLAY" : "CLEAN_PUBLISHED_SCRATCH");
                String outcome = access.executeWrite(cabinet, () ->
                {
                    trace.captureTenant();
                    if (result.replay())
                    {
                        cleanup.erase(attempt.row(), null, null);
                        return "REPLAY_ERASURE_RECORDED";
                    }
                    return cleanup.cleanPublishedScratch(attempt.row()) ? "SCRATCH_CLEAN_RECORDED" : "NO_ROW_CHANGED";
                });
                trace.observed("DOCUMENT_UPLOAD_CLEANUP", outcome);
                return result;
            } catch (RuntimeException failure)
            {
                if (observer.admitted)
                {
                    // A committed one-use admission/phase survives even if this scheduling hint fails.
                    String failedStage = trace.stage;
                    trace.at("MARK_UNCERTAIN");
                    try
                    {
                        boolean changed = write(cabinet, trace, () -> attempts.uncertain(uploadId));
                        trace.outcome = changed ? "HINT_RECORDED" : "HINT_NO_ROW_CHANGED";
                    } catch (RuntimeException scheduling)
                    {
                        trace.outcome = "HINT_FAILED";
                        trace.failed("DOCUMENT_RECOVERY_HINT_FAILED", trace.outcome, scheduling);
                    }
                    trace.at(failedStage);
                } else
                {
                    trace.outcome = "NOT_ADMITTED";
                }
                throw failure;
            }
        }
    }

    private Uploaded publish(UUID cabinet, UUID patient, Transfer transfer, StagedOriginal staged,
        PatientDocumentDiagnostics trace)
    {
        var attempt = transfer.row();
        if (!attempt.publishedKey(transfer.document()))
        {
            trace.at("SETTLE_REPLAY");
            return write(cabinet, trace, () ->
            {
                var current = active(patient, attempt);
                current.requireAvailable();
                if (!Objects.equals(current.sha256(), staged.sha256())
                    || !Objects.equals(current.size(), staged.size()))
                {
                    throw new PatientDocumentFailure("DOCUMENT_REPLAY_CONFLICT", 409);
                }
                attempts.cancel(attempt.id());
                return new Uploaded(current.response(), true);
            });
        }
        trace.at("CHECK_PUBLICATION");
        write(cabinet, trace, () -> active(patient, attempt));
        // The OS guard, not a JDBC session, spans physical publication and final clinical admission.
        trace.at("PHYSICAL_PUBLICATION");
        var receipt = storage.publish(attempt.candidate(), staged);
        trace.at("SETTLE_PUBLICATION");
        return write(cabinet, trace, () ->
        {
            var current = active(patient, attempt);
            if (!attempt.publishedKey(current) || receipt.provider() != attempt.candidate().provider()
                || !receipt.key().equals(attempt.candidate().key()) || !attempts.settle(attempt.id())
                || !documents.candidate(current.id(), "AVAILABLE", staged.mediaType(), staged.size(), staged.sha256(),
                    receipt, null))
            {
                throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
            }
            trace.at("AUDIT_PUBLICATION");
            audit.recordEvent(cabinet, "document", current.id(), "CREATE", null);
            trace.at("PUBLISHED_METADATA");
            return new Uploaded(documents.find(patient, current.id()).response(), false);
        });
    }

    private PatientDocumentRepository.Stored writable(UUID patient, PatientDocumentUploadAttempt attempt)
    {
        lock.beforeDeletion(patient);
        var stored = documents.find(patient, attempt.documentId());
        stored.requireNotDeleting();
        lock.requireNoPendingDeletion(patient, stored.consultationId());
        documents.requireWritable(patient, stored.consultationId());
        return stored;
    }

    private PatientDocumentRepository.Stored active(UUID patient, PatientDocumentUploadAttempt attempt)
    {
        var stored = writable(patient, attempt);
        var current = attempts.find(attempt.id());
        if (current.cancelled() || !current.active() || !account.requireId().equals(current.actor()))
        {
            throw pending();
        }
        return stored;
    }

    /** One observer per admitted request. Only the real writer may advance its outstanding provider call. */
    private final class UploadJournal implements DocumentTransferObserver
    {
        /** Trusted cabinet for fresh, short authorization boundaries. */
        private final UUID cabinet;
        /** Parent fence. */
        private final UUID patient;
        /** One-use immutable namespace. */
        private final PatientDocumentUploadAttempt attempt;
        /** Request lifetime and cooperative cancellation. */
        private final PatientDocumentTransferGate.Writer writer;
        /** Invocation-local stage and trusted IDs, never a provider handle or storage key. */
        private final PatientDocumentDiagnostics trace;
        /** True only if this request, rather than a competing writer, activated the row. */
        private boolean admitted;
        /** At most one dispatched mutation may await acknowledgement. */
        private ProviderCall outstanding;
        /** Parts are single dispatch and monotonically numbered for this upload. */
        private int nextPart = 1;

        UploadJournal(UUID cabinet, UUID patient, PatientDocumentUploadAttempt attempt,
            PatientDocumentTransferGate.Writer writer, PatientDocumentDiagnostics trace)
        {
            this.cabinet = cabinet;
            this.patient = patient;
            this.attempt = attempt;
            this.writer = writer;
            this.trace = trace;
        }

        @Override
        public void checkpoint()
        {
            writer.check();
        }

        @Override
        public void before(String phase, String handle)
        {
            checkpoint();
            if ("STAGE".equals(phase) && !admitted)
            {
                trace.at("ACTIVATE_WRITER");
                write(cabinet, trace, () ->
                {
                    writable(patient, attempt);
                    if (!account.requireId().equals(attempt.actor())
                        || !attempts.activate(attempt.id(), ownership.instanceId()))
                    {
                        throw pending();
                    }
                    return null;
                });
                admitted = true;
                trace.at("STAGE");
            } else if (("CREATE".equals(phase) && handle == null) || ("COMPLETE".equals(phase) && handle != null))
            {
                dispatch(new ProviderCall(phase, handle, null));
            } else
            {
                throw pending(); // Never dispatch a part without a journaled number.
            }
        }

        @Override
        public void beforePart(String handle, int number)
        {
            checkpoint();
            if (handle == null || handle.isBlank() || number != nextPart || number > 10000)
            {
                throw pending();
            }
            dispatch(new ProviderCall("UPLOAD_PART", handle, number));
            nextPart++;
        }

        private void dispatch(ProviderCall call)
        {
            if (!admitted || outstanding != null)
            {
                throw pending();
            }
            trace.at("JOURNAL_DISPATCH_" + call.phase()); // Only CREATE, UPLOAD_PART or COMPLETE can reach here.
            write(cabinet, trace, () ->
            {
                active(patient, attempt);
                attempts.beforeCall(attempt.id(), call);
                return null;
            });
            outstanding = call;
            trace.at("PROVIDER_" + call.phase());
        }

        @Override
        public void notSent(String phase)
        {
            var call = outstanding;
            if (call == null || !call.phase().equals(phase))
            {
                throw pending();
            }
            write(cabinet, trace, () ->
            {
                attempts.notSent(attempt.id(), call);
                return null;
            });
            outstanding = null;
        }

        @Override
        public void succeeded(String phase, String handle)
        {
            var call = outstanding;
            if (call == null || !call.phase().equals("PART".equals(phase) ? "UPLOAD_PART" : phase)
                || handle == null || handle.isBlank() || (call.uploadId() != null && !handle.equals(call.uploadId())))
            {
                throw pending();
            }
            trace.at("JOURNAL_ACKNOWLEDGE_" + call.phase());
            write(cabinet, trace, () ->
            {
                // Deletion may be accepted during the call. Preserve its response, without authorizing another call.
                attempts.acknowledge(attempt.id(), call, handle);
                return null;
            });
            outstanding = null;
            trace.at("COMPLETE".equals(call.phase()) ? "VERIFY_PUBLISHED" : "STAGE");
        }
    }

    private static PatientDocumentFailure pending()
    {
        return new PatientDocumentFailure("DOCUMENT_UPLOAD_PENDING", 409);
    }

    private <T> T write(UUID cabinet, PatientDocumentDiagnostics trace, Supplier<T> operation)
    {
        return access.executeWrite(cabinet, () ->
        {
            trace.captureTenant();
            return transactions.execute(tx -> operation.get());
        });
    }

    static String filename(String name)
    {
        if (name == null || name.isBlank() || name.length() > 255
            || name.codePoints().anyMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c)))
        {
            throw new PatientDocumentFailure("INVALID_INPUT", 400);
        }
        return name;
    }

    static String validateReservation(String name, String declaredType, Long declaredSize)
    {
        filename(name);
        if (declaredSize == null || declaredSize <= 0)
        {
            throw new PatientDocumentFailure("INVALID_INPUT", 400);
        }
        String requiredType = extensionType(name);
        if (!requiredType.equals(declaredType))
        {
            throw new PatientDocumentFailure("DOCUMENT_TYPE_UNSUPPORTED", 415);
        }
        return requiredType;
    }

    private static String extensionType(String name)
    {
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = Map.of("pdf", "application/pdf", "png", "image/png", "jpg", "image/jpeg",
            "jpeg", "image/jpeg").get(extension);
        if (type == null)
        {
            throw new PatientDocumentFailure("DOCUMENT_TYPE_UNSUPPORTED", 415);
        }
        return type;
    }

    private record Transfer(PatientDocumentUploadAttempt row, PatientDocumentRepository.Stored document)
    {
    }

    record Reservation(UUID uploadId, UUID documentId)
    {
    }

    record ReservationRequest(UUID requestId, String originalFilename, String declaredMediaType, Long declaredSizeBytes,
                              String category, UUID consultationId)
    {
    }

    record Uploaded(PatientDocumentResponse document, boolean replay)
    {
    }
}

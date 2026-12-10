package com.docukore.cabinet.patient;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import com.docukore.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;
import java.util.UUID;

/** Authorized public metadata and pre-audited stream acquisition; streaming never needs a tenant callback. */
@Service
class PatientDocumentService
{
    /** Supported clinical metadata categories. */
    static final Set<String> CATEGORIES = Set.of("PRIOR_RECORD", "LAB_RESULT", "IMAGING", "REPORT", "OTHER");
    /** Authenticated cabinet resolution. */
    private final CabinetAuthorizationService authorization;
    /** Current authenticated actor. */
    private final CurrentAccount account;
    /** Fresh permission and tenant admission. */
    private final AuthorizedCabinetAccessWithPermissions access;
    /** Tenant metadata persistence. */
    private final PatientDocumentRepository documents;
    /** Parent deletion coordination. */
    private final PatientRecordLock lock;
    /** Private original storage. */
    private final OriginalDocumentStorage storage;
    /** Live read and physical transfer claims. */
    private final PatientDocumentTransferGate transfers;
    /** Metadata-only append audit. */
    private final AuditService audit;
    /** Explicit short database boundaries. */
    private final TransactionTemplate transactions;

    PatientDocumentService(CabinetAuthorizationService authorization, CurrentAccount account,
        AuthorizedCabinetAccessWithPermissions access, PatientDocumentRepository documents, PatientRecordLock lock,
        OriginalDocumentStorage storage, PatientDocumentTransferGate transfers, AuditService audit,
        @Qualifier("transactionManager") PlatformTransactionManager transactionManager)
    {
        this.authorization = authorization;
        this.account = account;
        this.access = access;
        this.documents = documents;
        this.lock = lock;
        this.storage = storage;
        this.transfers = transfers;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    PatientDocumentPageResponse list(UUID patient, UUID consultation, String scope, boolean inactive,
        int page, int size)
    {
        if (page < 0 || size < 1 || size > 100 || !Set.of("all", "general", "consultation").contains(scope)
            || ("general".equals(scope) && consultation != null))
        {
            throw new PatientDocumentFailure("INVALID_INPUT", 400);
        }
        return access.executeRead(cabinet(), () -> transactions.execute(tx ->
        {
            documents.requireAssociation(patient, consultation);
            var result = documents.page(patient, consultation, scope, inactive, page, size);
            audit.recordEvent(TenantContext.requireCabinetId(), "medical_record", patient, "VIEW", null);
            return result;
        }));
    }

    PatientDocumentResponse get(UUID patient, UUID document)
    {
        return access.executeRead(cabinet(), () -> transactions.execute(tx ->
        {
            var result = documents.find(patient, document);
            result.requireAvailable();
            audit.recordEvent(TenantContext.requireCabinetId(), "document", document, "VIEW", null);
            return result.response();
        }));
    }

    PatientDocumentResponse patch(UUID patient, UUID document, Patch patch)
    {
        if (patch == null || (patch.category() == null && patch.active() == null))
        {
            throw new PatientDocumentFailure("INVALID_INPUT", 400);
        }
        category(patch.category());
        return access.executeWrite(cabinet(), () -> transactions.execute(tx ->
        {
            lock.beforeDeletion(patient);
            var before = documents.find(patient, document);
            lock.requireNoPendingDeletion(patient, before.consultationId());
            documents.requireWritable(patient, before.consultationId());
            before.requireAvailable();
            documents.patch(document, patch.category(), patch.active(), account.requireId());
            audit.recordEvent(TenantContext.requireCabinetId(), "document", document, "UPDATE", null);
            return documents.find(patient, document).response();
        }));
    }

    Opened open(UUID patient, UUID document, String requestedRange, boolean download)
    {
        UUID cabinet = cabinet();
        var before = access.executeRead(cabinet, () -> transactions.execute(tx -> readable(patient, document)));
        ByteRange range = range(requestedRange, before.size());
        // A stalled provider open must not retain the patient lock or a runtime connection.
        InputStream stream = transfers.track(document, storage.open(before.receipt(), range.offset(), range.length()));
        try
        {
            return access.executeRead(cabinet, () -> transactions.execute(tx ->
            {
                var current = readable(patient, document);
                if (!before.receipt().equals(current.receipt()))
                {
                    throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
                }
                audit.recordEvent(cabinet, "document", document, download ? "EXPORT" : "VIEW", null);
                return new Opened(current.response(), range, stream);
            }));
        } catch (RuntimeException failure)
        {
            try
            {
                stream.close();
            } catch (IOException ignored)
            {
                // Preserve the sanitized original failure.
            }
            throw failure;
        }
    }

    private PatientDocumentRepository.Stored readable(UUID patient, UUID document)
    {
        lock.beforeClinicalWrite(patient);
        var stored = documents.find(patient, document);
        lock.requireNoPendingDeletion(patient, stored.consultationId());
        stored.requireAvailable();
        return stored;
    }

    UUID cabinet()
    {
        return authorization.requireSoleAvailableCabinet(account.requireId());
    }

    static void category(String value)
    {
        if (value != null && !CATEGORIES.contains(value))
        {
            throw new PatientDocumentFailure("INVALID_INPUT", 400);
        }
    }

    static ByteRange range(String value, long size)
    {
        if (value == null)
        {
            return new ByteRange(0, size, false);
        }
        try
        {
            if (!value.matches("bytes=[0-9]*-[0-9]*"))
            {
                throw new IllegalArgumentException();
            }
            String[] parts = value.substring(6).split("-", -1);
            long start;
            long end;
            if (parts[0].isEmpty())
            {
                long suffix = Long.parseLong(parts[1]);
                if (suffix <= 0)
                {
                    throw new IllegalArgumentException();
                }
                start = suffix >= size ? 0 : size - suffix;
                end = size - 1;
            } else
            {
                start = Long.parseLong(parts[0]);
                end = parts[1].isEmpty() ? size - 1 : Math.min(Long.parseLong(parts[1]), size - 1);
            }
            if (start < 0 || start >= size || end < start)
            {
                throw new IllegalArgumentException();
            }
            return new ByteRange(start, end - start + 1, true);
        } catch (IllegalArgumentException failure)
        {
            throw new PatientDocumentFailure("DOCUMENT_RANGE_INVALID", 416, size);
        }
    }

    record Patch(String category, Boolean active)
    {
    }

    record ByteRange(long offset, long length, boolean partial)
    {
    }

    record Opened(PatientDocumentResponse document, ByteRange range, InputStream stream)
    {
    }
}

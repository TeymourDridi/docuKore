package com.docukore.cabinet.patient.document;

import java.io.InputStream;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Private immutable-original storage. Callers own authorization and durable journal fences; adapters own the physical
 * writer guard from admission through staging, publication and staged close. Publication never bulk-transfers bytes.
 */
public interface OriginalDocumentStorage
{
    /** @return the installation-selected provider for recovery routing, independent of storage health */
    Provider provider();

    /**
     * Builds the physical namespace for this cabinet and immutable upload attempt; does not create artifacts.
     * @param cabinetId identifier of the cabinet that owns the document
     * @param attemptId identifier of the immutable upload attempt
     * @return candidate identifying the storage key, installation owner and writer instance for this attempt
     */
    Candidate prepare(UUID cabinetId, UUID attemptId);

    StagedOriginal stage(InputStream input, Candidate candidate, Long expectedLength);

    default StagedOriginal stage(InputStream input, Candidate candidate, Long expectedLength,
        DocumentTransferObserver observer)
    {
        // A legacy adapter must never silently bypass admission.
        throw ProtectedDocumentFiles.unavailable();
    }

    Receipt publish(Candidate candidate, StagedOriginal original);

    InputStream open(Receipt receipt, long offset, long length);

    /**
     * Erases only the fenced candidate. Under the guard, establish that no writer or dispatched call can still write,
     * then record settlement before removing the evidence. Settlement alone is not an erasure receipt.
     * @param candidate upload attempt to erase
     * @param fence checks that erasure is authorized and returns the outstanding provider call, or null if none
     * @param acknowledgeProviderCall callback that acknowledges settlement only when a provider call was dispatched
     */
    default void cleanAttempt(Candidate candidate, Supplier<ProviderCall> fence, Runnable acknowledgeProviderCall)
    {
        eraseAfterSettlement(candidate, fence, call ->
        {
            if (call != null)
            {
                acknowledgeProviderCall.run();
            }
        });
    }

    /**
     * Records settlement under the verified guard before erasing the candidate.
     * @param candidate upload attempt to erase
     * @param fence checks that erasure is authorized and returns the outstanding provider call, or null if none
     * @param recordSettlement callback that receives the verified provider call, or null if none was dispatched
     */
    default void eraseAfterSettlement(Candidate candidate, Supplier<ProviderCall> fence,
        Consumer<ProviderCall> recordSettlement)
    {
        throw ProtectedDocumentFiles.unavailable();
    }

    /**
     * Removes only scratch after rechecking publication under the guard; never destroys the original.
     * @param candidate upload attempt whose scratch files may be removed
     * @param verifyPublished callback that confirms publication or throws to prevent cleanup
     */
    default void cleanScratch(Candidate candidate, Runnable verifyPublished)
    {
        throw ProtectedDocumentFiles.unavailable();
    }

    /**
     * Old callers lack a durable erasure fence. Fail closed rather than dispatching destructive cleanup.
     * @param candidate upload attempt identified by the legacy abort request
     */
    default void abort(Candidate candidate)
    {
        throw ProtectedDocumentFiles.unavailable();
    }

    /**
     * An old settlement check cannot authorize fenced erasure.
     * @param candidate upload attempt identified by the legacy abort request
     * @param verifyProviderSettled legacy callback that checks settlement but does not authorize erasure
     */
    default void abort(Candidate candidate, Runnable verifyProviderSettled)
    {
        throw ProtectedDocumentFiles.unavailable();
    }

    /**
     * A receipt remains sufficient to locate readable bytes, never to authorize erasure.
     * @param receipt read receipt identifying the original named in the deletion request
     */
    default void delete(Receipt receipt)
    {
        throw ProtectedDocumentFiles.unavailable();
    }

    /**
     * Exact outstanding provider call from the durable journal, never a public or diagnostic value.
     * @param phase fixed journal phase
     * @param uploadId provider multipart identity when known
     * @param partNumber exact one-based part number for a part transfer
     */
    record ProviderCall(String phase, String uploadId, Integer partNumber)
    {
        @Override
        public String toString()
        {
            return "DocumentProviderCall[redacted]";
        }
    }

    /** Fixed provider categories; deployment configuration selects the adapter, never a request. */
    enum Provider
    {
        /** Protected persistent local filesystem. */
        FILESYSTEM,
        /** Private hosted object storage. */
        S3
    }

    /**
     * Reserved exact key, suitable for durable cleanup before publication.
     * @param provider selected installation provider
     * @param key deterministic cabinet/document key
     * @param attemptId exact scratch attempt, absent for legacy receipts
     * @param ownerId installation scratch owner, absent for legacy receipts
     * @param instanceId writer instance, absent for legacy receipts
     */
    record Candidate(Provider provider, String key, UUID attemptId, UUID ownerId, UUID instanceId)
    {
        public Candidate(Provider provider, String key)
        {
            this(provider, key, null, null, null);
        }

        /** A read receipt identifies bytes; only an owned attempt with the matching key identifies their guard. */
        public void requireAttemptKey()
        {
            if (attemptId == null || ownerId == null || instanceId == null || key == null
                || !key.endsWith("/" + attemptId))
            {
                throw new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE);
            }
        }

        public Candidate withOwnership(UUID attempt, UUID owner, UUID instance)
        {
            return new Candidate(provider, key, attempt, owner, instance);
        }

        public Receipt receipt()
        {
            return new Receipt(provider, key, null);
        }

        @Override
        public String toString()
        {
            return "DocumentCandidate[redacted]";
        }
    }

    /**
     * Durable internal receipt; it is never a frontend URL or response.
     * @param provider selected installation provider
     * @param key exact immutable-original key
     * @param version published provider version, null for unversioned or reserved objects
     */
    record Receipt(Provider provider, String key, String version)
    {
        @Override
        public String toString()
        {
            return "DocumentReceipt[redacted]";
        }
    }
}

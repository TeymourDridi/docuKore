package com.docukore.cabinet.patient.document;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** HOSTED private S3 adapter, using seekable staging and sequential known-length SDK multipart bodies. */
public final class S3OriginalDocumentStorage implements OriginalDocumentStorage
{
    /** Upload diagnostics use fixed categories and the existing request correlation only. */
    private static final Logger LOG = LoggerFactory.getLogger(S3OriginalDocumentStorage.class);
    /** S3 minimum nonfinal multipart part length. */
    private static final long MIN_PART = 5L * 1024 * 1024;
    /** S3 maximum multipart part length. */
    private static final long MAX_PART = 5L * 1024 * 1024 * 1024;
    /** Installation-owned single-dispatch transport. */
    private final S3Client client;
    /** Private installation bucket, never returned to clinical callers. */
    private final String bucket;
    /** Trusted installation key namespace. */
    private final String prefix;
    /** Protected replayable private spool. */
    private final Path scratch;
    /** Cross-process attempt scratch ownership. */
    private final DocumentWriterOwnership ownership;
    /** Serialized resource-conscious format parser. */
    private final DocumentUploadValidator validator;
    /** Default observer; a per-operation observer is never shared across attempts. */
    private final DocumentTransferObserver observer;
    /** Exact-key provider settlement and erasure. */
    private final S3DocumentArtifacts artifacts;

    public S3OriginalDocumentStorage(S3Client client, String bucket, String prefix, Path scratch,
        DocumentUploadValidator validator)
    {
        this(client, bucket, prefix, scratch, validator, new DocumentWriterOwnership(scratch),
            DocumentTransferObserver.NONE);
    }

    public S3OriginalDocumentStorage(S3Client client, String bucket, String prefix, Path scratch,
        DocumentUploadValidator validator, DocumentWriterOwnership ownership, DocumentTransferObserver observer)
    {
        if (client == null || bucket == null || bucket.isBlank() || prefix == null
            || !prefix.matches("[a-zA-Z0-9/_-]*") || prefix.contains("//"))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        this.client = client;
        this.ownership = ownership;
        this.observer = observer == null ? DocumentTransferObserver.NONE : observer;
        this.bucket = bucket;
        this.prefix = prefix.isEmpty() || prefix.endsWith("/") ? prefix : prefix + "/";
        this.scratch = ProtectedDocumentFiles.root(scratch);
        this.validator = validator;
        this.artifacts = new S3DocumentArtifacts(client, bucket);
    }

    @Override
    public Candidate prepare(UUID cabinetId, UUID attemptId)
    {
        return new Candidate(Provider.S3, prefix + cabinetId + "/" + attemptId, attemptId,
            ownership.ownerId(), ownership.instanceId());
    }

    @Override
    public StagedOriginal stage(InputStream input, Candidate candidate, Long expectedLength)
    {
        return stage(input, candidate, expectedLength, observer);
    }

    @Override
    public StagedOriginal stage(InputStream input, Candidate candidate, Long expectedLength,
        DocumentTransferObserver transferObserver)
    {
        var journal = transferObserver == null ? observer : transferObserver;
        StagedOriginal original;
        try
        {
            validate(candidate == null ? null : candidate.receipt());
            candidate.requireAttemptKey();
            original = ProtectedDocumentFiles.stage(ownership, input, candidate, expectedLength, validator, journal);
        } catch (DocumentStorageException failure)
        {
            if (failure.code() == DocumentStorageException.Code.UNAVAILABLE)
            {
                warnUploadFailure("STAGE", "STAGING_UNAVAILABLE");
            }
            throw failure;
        }
        try
        {
            original.retainScratch();
            upload(candidate, original, journal);
            return original;
        } catch (RuntimeException | Error failure)
        {
            // Closing releases the physical guard, never the multipart evidence or the private replay spool.
            try
            {
                original.close();
            } catch (RuntimeException closing)
            {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    private void upload(Candidate candidate, StagedOriginal original, DocumentTransferObserver journal)
    {
        try
        {
            ProtectedDocumentFiles.checkPath(scratch, original.path());
        } catch (IOException exception)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        long size = original.size(); // Counted while writing the private spool, not taken from the request.
        long partSize = partSize(size);
        var create = CreateMultipartUploadRequest.builder().bucket(bucket).key(candidate.key())
            .contentType(original.mediaType()).metadata(Map.of(S3DocumentArtifacts.ATTEMPT_TAG,
                candidate.attemptId().toString())).build();
        original.check();
        journal.before("CREATE", null);
        var created = provider("CREATE", () -> client.createMultipartUpload(create));
        String uploadId = requiredResponse("CREATE", created == null ? null : created.uploadId());
        journal.succeeded("CREATE", uploadId);
        var parts = new ArrayList<CompletedPart>();
        for (long offset = 0; offset < size; offset += partSize)
        {
            original.check();
            journal.checkpoint();
            long start = offset;
            long length = Math.min(partSize, size - start);
            RequestBody body = RequestBody.fromContentProvider(() -> part(original.path(), start, length),
                length, "application/octet-stream");
            int number = parts.size() + 1;
            var request = UploadPartRequest.builder().bucket(bucket).key(candidate.key()).uploadId(uploadId)
                .partNumber(number).contentLength(length).build();
            journal.beforePart(uploadId, number);
            var uploaded = provider("UPLOAD_PART", () -> client.uploadPart(request, body));
            String etag = requiredResponse("UPLOAD_PART", uploaded == null ? null : uploaded.eTag());
            journal.succeeded("UPLOAD_PART", uploadId);
            parts.add(CompletedPart.builder().partNumber(number).eTag(etag).build());
        }
        original.publication(() -> complete(candidate, uploadId, parts, size, journal), null);
    }

    @Override
    public Receipt publish(Candidate candidate, StagedOriginal original)
    {
        validate(candidate == null ? null : candidate.receipt());
        candidate.requireAttemptKey();
        if (!candidate.equals(original.candidate()))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        return original.complete();
    }

    private Receipt complete(Candidate candidate, String uploadId, List<CompletedPart> parts, long expectedSize,
        DocumentTransferObserver journal)
    {
        // The one-use reservation owns the attempt key; completion needs no provider-specific write condition.
        var request = CompleteMultipartUploadRequest.builder().bucket(bucket).key(candidate.key()).uploadId(uploadId)
            .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build()).build();
        journal.before("COMPLETE", uploadId);
        var completed = provider("COMPLETE", () -> client.completeMultipartUpload(request));
        requiredResponse("COMPLETE", completed == null ? null : completed.eTag());
        // Commit the acknowledged mutation before the independent, read-only publication check.
        journal.succeeded("COMPLETE", uploadId);
        String version = completed.versionId();
        if (version != null && version.isBlank())
        {
            warnUploadFailure("VERIFY", "INVALID_VERSION");
            throw ProtectedDocumentFiles.unavailable();
        }
        var object = provider("VERIFY", () -> artifacts.head(candidate.key(), version));
        if (!S3DocumentArtifacts.sameVersion(version, object) || !S3DocumentArtifacts.belongsTo(candidate, object))
        {
            warnUploadFailure("VERIFY", "OBJECT_IDENTITY_MISMATCH");
            throw ProtectedDocumentFiles.unavailable();
        }
        if (expectedSize <= 0 || object.contentLength() == null || object.contentLength() != expectedSize)
        {
            warnUploadFailure("VERIFY", "OBJECT_SIZE_MISMATCH");
            throw ProtectedDocumentFiles.unavailable();
        }
        return new Receipt(Provider.S3, candidate.key(), version);
    }

    private static String requiredResponse(String phase, String value)
    {
        if (value == null || value.isBlank())
        {
            warnUploadFailure(phase, "INVALID_RESPONSE");
            throw ProtectedDocumentFiles.unavailable();
        }
        return value;
    }

    private static <T> T provider(String phase, Supplier<T> call)
    {
        try
        {
            return call.get();
        } catch (S3Exception failure)
        {
            S3UploadDiagnostics.service(LOG, phase, failure);
            throw ProtectedDocumentFiles.unavailable();
        } catch (RuntimeException failure)
        {
            S3UploadDiagnostics.client(LOG, phase, failure);
            throw ProtectedDocumentFiles.unavailable();
        }
    }

    private static void warnUploadFailure(String phase, String code)
    {
        LOG.warn("event=DOCUMENT_UPLOAD_FAILED operation=UPLOAD phase={} failureCode={}", phase, code);
    }

    static long partSize(long size)
    {
        long required = size <= 0 ? MIN_PART : (size - 1) / 10_000 + 1;
        if (required > MAX_PART)
        {
            // Actual S3 multipart protocol boundary, not a product upload policy.
            throw ProtectedDocumentFiles.unavailable();
        }
        return Math.max(MIN_PART, required);
    }

    private static InputStream part(Path path, long start, long length)
    {
        try
        {
            FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            channel.position(start);
            return new DocumentRangeInputStream(Channels.newInputStream(channel), length);
        } catch (IOException exception)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }

    @Override
    public InputStream open(Receipt receipt, long offset, long length)
    {
        validate(receipt);
        if (offset < 0 || length <= 0 || offset > Long.MAX_VALUE - length)
        {
            throw new DocumentStorageException(DocumentStorageException.Code.INVALID_RANGE);
        }
        try
        {
            var stream = client.getObject(GetObjectRequest.builder().bucket(bucket).key(receipt.key())
                .versionId(receipt.version()).range("bytes=" + offset + "-" + (offset + length - 1)).build());
            if (stream.response().contentLength() == null || stream.response().contentLength() != length
                || stream.response().contentRange() == null
                || !stream.response().contentRange().startsWith("bytes " + offset + "-"
                    + (offset + length - 1) + "/"))
            {
                stream.abort();
                throw ProtectedDocumentFiles.unavailable();
            }
            return new DocumentRangeInputStream(stream, length);
        } catch (S3Exception exception)
        {
            throw new DocumentStorageException(exception.statusCode() == 404
                ? DocumentStorageException.Code.NOT_FOUND : exception.statusCode() == 416
                    ? DocumentStorageException.Code.INVALID_RANGE : DocumentStorageException.Code.UNAVAILABLE);
        } catch (RuntimeException exception)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }

    @Override
    public void eraseAfterSettlement(Candidate candidate, Supplier<ProviderCall> fence,
        Consumer<ProviderCall> recordSettlement)
    {
        validate(candidate == null ? null : candidate.receipt());
        candidate.requireAttemptKey();
        try (var guard = ownership.acquire(candidate))
        {
            ProviderCall call = fence.get();
            ownership.verifyAttempt(candidate, guard);
            if (call != null && !hasSettlementProof(candidate, call))
            {
                throw new DocumentStorageException(DocumentStorageException.Code.WRITER_BUSY);
            }
            // Commit settlement before erasing the evidence a retry would need for an unacknowledged call.
            guard.check();
            recordSettlement.accept(call);
            guard.check();
            try
            {
                artifacts.erase(candidate);
            } catch (RuntimeException failure)
            {
                throw ProtectedDocumentFiles.unavailable();
            }
            ownership.cleanup(candidate, guard);
        }
    }

    private boolean hasSettlementProof(Candidate candidate, ProviderCall call)
    {
        try
        {
            return artifacts.proves(candidate, call);
        } catch (RuntimeException unreadable)
        {
            // A failed observation cannot settle an outstanding mutation, even if no artifact was observed.
            return false;
        }
    }

    @Override
    public void cleanScratch(Candidate candidate, Runnable verifyPublished)
    {
        validate(candidate == null ? null : candidate.receipt());
        candidate.requireAttemptKey();
        try (var guard = ownership.acquire(candidate))
        {
            verifyPublished.run();
            ownership.verifyAttempt(candidate, guard);
            ownership.cleanup(candidate, guard);
        }
    }

    @Override
    public void delete(Receipt receipt)
    {
        // Even a valid receipt does not carry the physical attempt, cancellation fence or provider evidence.
        throw ProtectedDocumentFiles.unavailable();
    }

    private void validate(Receipt receipt)
    {
        if (receipt == null || receipt.provider() != Provider.S3 || receipt.key() == null
            || !receipt.key().startsWith(prefix)
            || !receipt.key().substring(prefix.length()).matches("[0-9a-f-]{36}/[0-9a-f-]{36}"))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }
}

package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.DocumentStorageException.Code;
import com.docukore.cabinet.patient.document.S3DocumentDiagnostics.Operation;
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
    public Provider provider()
    {
        return Provider.S3;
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
                S3DocumentDiagnostics.stage(Operation.UPLOAD, "STAGE", "STAGING_UNAVAILABLE", failure);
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
        } catch (IOException | SecurityException failure)
        {
            throw S3DocumentDiagnostics.failed(Operation.UPLOAD, "STAGE", Code.UNAVAILABLE, failure);
        }
        long size = original.size(); // Counted while writing the private spool, not taken from the request.
        long partSize = partSize(size);
        var createWitness = new S3DispatchWitness();
        var create = CreateMultipartUploadRequest.builder().bucket(bucket).key(candidate.key())
            .contentType(original.mediaType()).metadata(Map.of(S3DocumentArtifacts.ATTEMPT_TAG,
                candidate.attemptId().toString())).overrideConfiguration(createWitness::attach).build();
        original.check();
        journal.before("CREATE", null);
        var created = mutation("CREATE", createWitness, journal, () -> client.createMultipartUpload(create));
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
            var witness = new S3DispatchWitness();
            var request = UploadPartRequest.builder().bucket(bucket).key(candidate.key()).uploadId(uploadId)
                .partNumber(number).contentLength(length).overrideConfiguration(witness::attach).build();
            journal.beforePart(uploadId, number);
            var uploaded = mutation("UPLOAD_PART", witness, journal, () -> client.uploadPart(request, body));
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
        var witness = new S3DispatchWitness();
        var request = CompleteMultipartUploadRequest.builder().bucket(bucket).key(candidate.key()).uploadId(uploadId)
            .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
            .overrideConfiguration(witness::attach).build();
        journal.before("COMPLETE", uploadId);
        var completed = mutation("COMPLETE", witness, journal, () -> client.completeMultipartUpload(request));
        requiredResponse("COMPLETE", completed == null ? null : completed.eTag());
        // Commit the acknowledged mutation before the independent, read-only publication check.
        journal.succeeded("COMPLETE", uploadId);
        String version = completed.versionId();
        if (version != null && version.isBlank())
        {
            S3DocumentDiagnostics.stage(Operation.UPLOAD, "VERIFY", "INVALID_VERSION");
            throw ProtectedDocumentFiles.unavailable();
        }
        var object = provider("VERIFY", () -> artifacts.head(candidate.key(), version));
        if (!S3DocumentArtifacts.sameVersion(version, object) || !S3DocumentArtifacts.belongsTo(candidate, object))
        {
            S3DocumentDiagnostics.stage(Operation.UPLOAD, "VERIFY", "OBJECT_IDENTITY_MISMATCH");
            throw ProtectedDocumentFiles.unavailable();
        }
        if (expectedSize <= 0 || object.contentLength() == null || object.contentLength() != expectedSize)
        {
            S3DocumentDiagnostics.stage(Operation.UPLOAD, "VERIFY", "OBJECT_SIZE_MISMATCH");
            throw ProtectedDocumentFiles.unavailable();
        }
        return new Receipt(Provider.S3, candidate.key(), version);
    }

    private static String requiredResponse(String phase, String value)
    {
        if (value == null || value.isBlank())
        {
            S3DocumentDiagnostics.stage(Operation.UPLOAD, phase, "INVALID_RESPONSE");
            throw ProtectedDocumentFiles.unavailable();
        }
        return value;
    }

    private static <T> T mutation(String phase, S3DispatchWitness witness, DocumentTransferObserver journal,
        Supplier<T> call)
    {
        try
        {
            return call.get();
        } catch (RuntimeException failure)
        {
            if (witness.knownNotSent())
            {
                // Only this invocation failed before reaching transport. Normal responses are handled separately.
                journal.notSent(phase);
            }
            throw S3DocumentDiagnostics.failed(Operation.UPLOAD, phase, Code.UNAVAILABLE, failure);
        }
    }

    private static <T> T provider(String phase, Supplier<T> call)
    {
        try
        {
            return call.get();
        } catch (RuntimeException failure)
        {
            throw S3DocumentDiagnostics.failed(Operation.UPLOAD, phase, Code.UNAVAILABLE, failure);
        }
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
        FileChannel channel = null;
        try
        {
            channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            channel.position(start);
            return new DocumentRangeInputStream(Channels.newInputStream(channel), length);
        } catch (IOException | RuntimeException failure)
        {
            if (channel != null)
            {
                try
                {
                    channel.close();
                } catch (IOException closing)
                {
                    failure.addSuppressed(closing);
                }
            }
            throw ProtectedDocumentFiles.unavailable(failure);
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
            var response = stream.response();
            if (response.contentLength() != null && response.contentLength() == length
                && response.contentRange() != null
                && response.contentRange().startsWith("bytes " + offset + "-" + (offset + length - 1) + "/"))
            {
                return new DocumentRangeInputStream(stream, length, (phase, original) ->
                    S3DocumentDiagnostics.failed(Operation.OPEN, phase, Code.UNAVAILABLE, original));
            }
            stream.abort();
        } catch (S3Exception refused)
        {
            var code = switch (refused.statusCode())
            {
                case 404 -> Code.NOT_FOUND;
                case 416 -> Code.INVALID_RANGE;
                default -> Code.UNAVAILABLE;
            };
            throw S3DocumentDiagnostics.failed(Operation.OPEN, "GET_OBJECT", code, refused);
        } catch (RuntimeException failure)
        {
            throw S3DocumentDiagnostics.failed(Operation.OPEN, "GET_OBJECT", Code.UNAVAILABLE, failure);
        }
        S3DocumentDiagnostics.stage(Operation.OPEN, "GET_OBJECT", "INVALID_RESPONSE");
        throw ProtectedDocumentFiles.unavailable();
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
                throw new DocumentStorageException(Code.SETTLEMENT_UNKNOWN);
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
                throw S3DocumentDiagnostics.failed(Operation.ERASE, "ARTIFACTS", Code.UNAVAILABLE, failure);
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
            // Distinguish a failed observation from a legitimate lack of proof. Neither permits erasure.
            String phase = switch (call.phase())
            {
                case "CREATE", "UPLOAD_PART", "COMPLETE" -> call.phase();
                case null, default -> "UNKNOWN";
            };
            throw S3DocumentDiagnostics.failed(Operation.SETTLEMENT_PROBE, phase, Code.SETTLEMENT_UNKNOWN, unreadable);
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

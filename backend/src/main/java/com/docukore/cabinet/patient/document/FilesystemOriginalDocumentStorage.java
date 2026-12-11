package com.docukore.cabinet.patient.document;

import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** LOCAL protected persistent filesystem, with exclusive creation and no request-derived paths. */
public final class FilesystemOriginalDocumentStorage implements OriginalDocumentStorage
{
    /** Secondary cleanup failures are independent of the stage failure that is rethrown. */
    private static final Logger LOG = PrivateDiagnostics.logger("document");
    /** Protected persistent originals directory. */
    private final Path root;
    /** Protected spool on the same filesystem. */
    private final Path scratch;
    /** Cross-process attempt scratch ownership. */
    private final DocumentWriterOwnership ownership;
    /** Serialized resource-conscious format parser. */
    private final DocumentUploadValidator validator;

    public FilesystemOriginalDocumentStorage(Path root, Path scratch, DocumentUploadValidator validator)
    {
        this(root, scratch, validator, new DocumentWriterOwnership(scratch));
    }

    public FilesystemOriginalDocumentStorage(Path root, Path scratch, DocumentUploadValidator validator,
        DocumentWriterOwnership ownership)
    {
        this.ownership = ownership;
        this.root = ProtectedDocumentFiles.root(root);
        this.scratch = ProtectedDocumentFiles.root(scratch);
        this.validator = validator;
        try
        {
            if (!Files.getFileStore(this.root).equals(Files.getFileStore(this.scratch)))
            {
                throw ProtectedDocumentFiles.unavailable();
            }
            ProtectedDocumentFiles.restrict(this.root, true);
            ProtectedDocumentFiles.restrict(this.scratch, true);
        } catch (IOException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    @Override
    public Provider provider()
    {
        return Provider.FILESYSTEM;
    }

    @Override
    public Candidate prepare(UUID cabinetId, UUID attemptId)
    {
        return new Candidate(Provider.FILESYSTEM, cabinetId + "/" + attemptId, attemptId,
            ownership.ownerId(), ownership.instanceId());
    }

    @Override
    public StagedOriginal stage(InputStream input, Candidate candidate, Long expectedLength)
    {
        return stage(input, candidate, expectedLength, DocumentTransferObserver.NONE);
    }

    @Override
    public StagedOriginal stage(InputStream input, Candidate candidate, Long expectedLength,
        DocumentTransferObserver observer)
    {
        validate(candidate == null ? null : candidate.receipt());
        candidate.requireAttemptKey();
        var staged = ProtectedDocumentFiles.stage(ownership, input, candidate, expectedLength, validator, observer);
        try
        {
            staged.publication(() ->
            {
                observer.checkpoint();
                return link(candidate, staged);
            }, null);
            return staged;
        } catch (RuntimeException failure)
        {
            try
            {
                staged.close();
            } catch (RuntimeException closing)
            {
                LOG.warn("event=DOCUMENT_STAGE_CLEANUP_FAILED stage=CLOSE_STAGED attemptId={} evidence={}",
                    candidate.attemptId(), DocumentFailureProjection.render(closing));
            }
            throw failure;
        }
    }

    @Override
    public Receipt publish(Candidate candidate, StagedOriginal original)
    {
        validate(candidate == null ? null : candidate.receipt());
        candidate.requireAttemptKey();
        if (original == null || !candidate.equals(original.candidate()))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        return original.complete();
    }

    private Receipt link(Candidate candidate, StagedOriginal original)
    {
        Path destination = root.resolve(candidate.key());
        try
        {
            ProtectedDocumentFiles.checkPath(root, destination);
            ProtectedDocumentFiles.ensureDirectory(destination.getParent());
            ProtectedDocumentFiles.checkPath(scratch, original.path());
            // Same-volume exclusive link publication is short, complete and never replaces an existing original.
            Files.createLink(destination, original.path());
            ProtectedDocumentFiles.restrict(destination, false);
            try (var channel = FileChannel.open(destination, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))
            {
                channel.force(true);
            }
            return candidate.receipt();
        } catch (IOException | RuntimeException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    @Override
    public InputStream open(Receipt receipt, long offset, long length)
    {
        validate(receipt);
        if (offset < 0 || length < 0)
        {
            throw new DocumentStorageException(DocumentStorageException.Code.INVALID_RANGE);
        }
        Path file = root.resolve(receipt.key());
        FileChannel channel = null;
        try
        {
            ProtectedDocumentFiles.checkPath(root, file);
            channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            if (offset > channel.size() || length > channel.size() - offset)
            {
                throw new DocumentStorageException(DocumentStorageException.Code.INVALID_RANGE);
            }
            channel.position(offset);
            return new DocumentRangeInputStream(Channels.newInputStream(channel), length);
        } catch (IOException | RuntimeException exception)
        {
            if (channel != null)
            {
                try
                {
                    channel.close();
                } catch (IOException closing)
                {
                    // Keep secondary OS evidence on the private original, not on a renderable public exception.
                    exception.addSuppressed(closing);
                }
            }
            if (exception instanceof DocumentStorageException safe)
            {
                throw safe;
            }
            if (exception instanceof NoSuchFileException)
            {
                throw new DocumentStorageException(DocumentStorageException.Code.NOT_FOUND, exception);
            }
            throw ProtectedDocumentFiles.unavailable(exception);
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
            guard.check();
            if (fence.get() != null)
            {
                // LOCAL has no independent asynchronous operation to acknowledge on the provider's behalf.
                throw new DocumentStorageException(DocumentStorageException.Code.WRITER_BUSY);
            }
            ownership.verifyAttempt(candidate, guard);
            guard.check();
            recordSettlement.accept(null);
            guard.check();
            eraseOriginal(candidate);
            ownership.cleanup(candidate, guard);
        }
    }

    @Override
    public void cleanScratch(Candidate candidate, Runnable verifyPublished)
    {
        validate(candidate == null ? null : candidate.receipt());
        candidate.requireAttemptKey();
        try (var guard = ownership.acquire(candidate))
        {
            guard.check();
            verifyPublished.run();
            ownership.cleanup(candidate, guard);
        }
    }

    private void eraseOriginal(Candidate candidate)
    {
        try
        {
            Path file = root.resolve(candidate.key());
            ProtectedDocumentFiles.checkPath(root, file);
            Files.deleteIfExists(file);
        } catch (IOException | SecurityException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    private static void validate(Receipt receipt)
    {
        if (receipt == null || receipt.provider() != Provider.FILESYSTEM || receipt.key() == null
            || !receipt.key().matches("[0-9a-f-]{36}/[0-9a-f-]{36}") || receipt.version() != null)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }
}

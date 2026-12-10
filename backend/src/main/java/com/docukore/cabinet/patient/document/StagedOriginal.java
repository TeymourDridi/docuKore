package com.docukore.cabinet.patient.document;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Supplier;

/** Protected staging file; its physical guard spans all publication callbacks and remains held until close. */
public final class StagedOriginal implements AutoCloseable
{
    /** Protected exact-byte spool. */
    private final Path path;
    /** Immutable durable journal identity. */
    private final OriginalDocumentStorage.Candidate candidate;
    /** Verified original length. */
    private final long size;
    /** End-to-end application digest. */
    private final String sha256;
    /** Structurally verified format. */
    private final String mediaType;
    /** Scratch authority retained through parsing, provider calls and close. */
    private final DocumentWriterOwnership ownership;
    /** Live cross-process scratch lock. */
    private final DocumentWriterOwnership.Guard guard;
    /** Idempotent staged lifetime boundary. */
    private boolean closed;
    /** Once retained, scratch may only be removed by explicit fenced cleanup. */
    private boolean retained;
    /** Once dispatched, no result (including an exception) can re-arm completion. */
    private boolean dispatched;
    /** A callback cannot re-enter close and release the lock while physical publication is in progress. */
    private boolean publishing;
    /** Optional adapter discard of a definitely uncompleted, unretained session. */
    private Runnable cleanup;
    /** Short provider completion, never bulk transfer. */
    private Supplier<OriginalDocumentStorage.Receipt> publication;

    StagedOriginal(Path path, OriginalDocumentStorage.Candidate candidate, long size, String sha256, String mediaType,
        DocumentWriterOwnership ownership, DocumentWriterOwnership.Guard guard)
    {
        this.path = path;
        this.candidate = candidate;
        this.size = size;
        this.sha256 = sha256;
        this.mediaType = mediaType;
        this.ownership = Objects.requireNonNull(ownership);
        this.guard = Objects.requireNonNull(guard);
    }

    synchronized void publication(Supplier<OriginalDocumentStorage.Receipt> complete, Runnable discard)
    {
        check();
        if (dispatched || publication != null)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        publication = Objects.requireNonNull(complete);
        cleanup = discard;
    }

    synchronized OriginalDocumentStorage.Receipt complete()
    {
        check();
        if (publication == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        var operation = publication;
        publication = null;
        cleanup = null;
        dispatched = true;
        publishing = true;
        try
        {
            return operation.get();
        } catch (RuntimeException | Error failure)
        {
            // A physical completion may have happened. Retain evidence instead of retrying or aborting on close.
            retained = true;
            throw failure;
        } finally
        {
            publishing = false;
        }
    }

    synchronized void retainScratch()
    {
        check();
        retained = true;
    }

    Path path()
    {
        return path;
    }

    OriginalDocumentStorage.Candidate candidate()
    {
        return candidate;
    }

    public long size()
    {
        return size;
    }

    public String sha256()
    {
        return sha256;
    }

    public String mediaType()
    {
        return mediaType;
    }

    synchronized void check()
    {
        if (closed)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        guard.check();
    }

    @Override
    public synchronized void close()
    {
        if (publishing)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        if (!closed)
        {
            try
            {
                check();
                if (!retained)
                {
                    if (cleanup != null)
                    {
                        cleanup.run();
                    }
                    ownership.cleanup(candidate, guard);
                }
            } finally
            {
                closed = true;
                publication = null;
                cleanup = null;
                guard.close();
            }
        }
    }

    @Override
    public String toString()
    {
        return "StagedOriginal[redacted]";
    }
}

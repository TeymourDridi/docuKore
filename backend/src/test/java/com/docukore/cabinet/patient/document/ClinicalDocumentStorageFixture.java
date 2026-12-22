package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.cabinet.patient.document.DocumentTransferObserver;
import com.docukore.cabinet.patient.document.DocumentUploadValidator;
import com.docukore.cabinet.patient.document.FilesystemOriginalDocumentStorage;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage;
import com.docukore.cabinet.patient.document.S3OriginalDocumentStorage;
import com.docukore.cabinet.patient.document.StagedOriginal;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real storage adapters with attempt-specific interleavings for the authenticated clinical lifecycle tests. */
final class ClinicalDocumentStorageFixture implements OriginalDocumentStorage
{
    /** Protected, test-owned physical roots. */
    private final Path root;
    /** All LOCAL guard, publication and erasure behavior comes from the real adapter. */
    private final FilesystemOriginalDocumentStorage delegate;
    /** Optional real HOSTED adapter; existing LOCAL candidates still belong to the LOCAL volume. */
    volatile S3OriginalDocumentStorage hosted;
    /** One-shot rendezvous, independent even for simultaneous PUTs. */
    private final ConcurrentHashMap<Site, Pause> pauses = new ConcurrentHashMap<>();
    /** Simulates request loss at the LOCAL physical publication boundary after one-use admission. */
    volatile Candidate stopAtPublication;
    /** Exact journaled candidate whose guarded cleanup fails before erasure. */
    volatile Candidate failCleanup;
    /** Exact candidate for which the worker stops after physical erase but before acknowledging it. */
    volatile Candidate crashAfterErase;
    /** Only this original loses its transport after returning a prefix of the authorized range. */
    volatile Receipt interruptRead;

    ClinicalDocumentStorageFixture(Path root)
    {
        this.root = root;
        this.delegate = new FilesystemOriginalDocumentStorage(root.resolve("originals"), root.resolve("scratch"),
            new DocumentUploadValidator());
    }

    @Override
    public Provider provider()
    {
        return hosted == null ? Provider.FILESYSTEM : Provider.S3;
    }

    @Override
    public Candidate prepare(UUID cabinet, UUID document)
    {
        var selected = hosted;
        return selected == null ? delegate.prepare(cabinet, document) : selected.prepare(cabinet, document);
    }

    private OriginalDocumentStorage adapter(Provider provider)
    {
        if (provider == Provider.FILESYSTEM)
        {
            return delegate;
        }
        var selected = hosted;
        if (provider != Provider.S3 || selected == null)
        {
            throw new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE);
        }
        return selected;
    }

    @Override
    public StagedOriginal stage(InputStream input, Candidate candidate, Long length)
    {
        return stage(input, candidate, length, DocumentTransferObserver.NONE);
    }

    @Override
    public StagedOriginal stage(InputStream input, Candidate candidate, Long length, DocumentTransferObserver observer)
    {
        // The delegate admits STAGE under its guard, then writes each returned buffer before requesting the next.
        var controlled = new FilterInputStream(input)
        {
            /** Reading the second buffer means that the delegate already wrote the first to disk. */
            private boolean firstRead = true;

            @Override
            public int read(byte[] bytes, int offset, int count) throws IOException
            {
                if (firstRead)
                {
                    meet(candidate, Point.READING);
                    firstRead = false;
                    return super.read(bytes, offset, Math.min(count, 16));
                }
                meet(candidate, Point.PARTIALLY_WRITTEN);
                return super.read(bytes, offset, count);
            }
        };
        if (candidate.provider() != Provider.FILESYSTEM || !candidate.equals(stopAtPublication))
        {
            return adapter(candidate.provider()).stage(controlled, candidate, length, observer);
        }
        // At this injected LOCAL boundary, leave the same durable ACTIVE row and marked scratch as sudden writer loss.
        // The real staged handle retains ambiguous completion evidence on Error and releases only its guard on close.
        var parsed = new AtomicBoolean();
        var stopped = new DocumentTransferObserver()
        {
            @Override
            public void before(String phase, String handle)
            {
                observer.before(phase, handle);
            }

            @Override
            public void checkpoint()
            {
                observer.checkpoint();
                if (parsed.get())
                {
                    throw new WorkerStopped();
                }
            }
        };
        var staged = delegate.stage(controlled, candidate, length, stopped);
        parsed.set(true);
        return staged;
    }

    @Override
    public Receipt publish(Candidate candidate, StagedOriginal original)
    {
        Receipt receipt = adapter(candidate.provider()).publish(candidate, original);
        // The original and scratch now both exist; the caller still owns the live staged guard.
        meet(candidate, Point.PUBLISHED);
        return receipt;
    }

    @Override
    public InputStream open(Receipt receipt, long offset, long length)
    {
        var opened = adapter(receipt.provider()).open(receipt, offset, length);
        if (!receipt.equals(interruptRead))
        {
            return opened;
        }
        return new FilterInputStream(opened)
        {
            /** Prefix before the injected failure; large downloads exceed the servlet's response buffer. */
            private int remaining = (int) Math.min(32768, length / 2);

            @Override
            public int read(byte[] bytes, int start, int count) throws IOException
            {
                if (remaining == 0)
                {
                    throw new IOException("Fictional transfer interruption");
                }
                int read = super.read(bytes, start, Math.min(remaining, count));
                remaining -= read;
                return read;
            }
        };
    }

    @Override
    public void abort(Candidate candidate)
    {
        adapter(candidate.provider()).abort(candidate);
    }

    @Override
    public void delete(Receipt receipt)
    {
        adapter(receipt.provider()).delete(receipt);
    }

    @Override
    public void eraseAfterSettlement(Candidate candidate, Supplier<ProviderCall> fence,
        Consumer<ProviderCall> recordSettlement)
    {
        // Delay the selected worker, NOT the physical guard: a writer can still win before this probe starts.
        meet(candidate, Point.CLEANUP_SELECTED);
        adapter(candidate.provider()).eraseAfterSettlement(candidate, fence, call ->
        {
            recordSettlement.accept(call);
            if (candidate.equals(failCleanup))
            {
                throw new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE);
            }
        });
        if (candidate.equals(crashAfterErase))
        {
            // Bypass the ordinary storage-failure handler, just as a process lost here cannot record FAILED.
            throw new WorkerStopped();
        }
    }

    @Override
    public void cleanScratch(Candidate candidate, Runnable verifyPublished)
    {
        adapter(candidate.provider()).cleanScratch(candidate, verifyPublished);
    }

    Path original(Candidate candidate)
    {
        return root.resolve("originals").resolve(candidate.key());
    }

    Path scratch(Candidate candidate)
    {
        return root.resolve("scratch").resolve(candidate.ownerId().toString())
            .resolve(candidate.instanceId().toString()).resolve(candidate.attemptId().toString());
    }

    Pause pause(UUID attempt, Point point)
    {
        var site = new Site(attempt, point);
        var pause = new Pause(site);
        if (pauses.putIfAbsent(site, pause) != null)
        {
            throw new IllegalStateException("Duplicate fixture pause");
        }
        return pause;
    }

    private void meet(Candidate candidate, Point point)
    {
        var pause = pauses.remove(new Site(candidate.attemptId(), point));
        if (pause != null)
        {
            pause.arrived.countDown();
            try
            {
                assertTrue(pause.release.await(30, TimeUnit.SECONDS), "Fixture worker was not released");
            } catch (InterruptedException failure)
            {
                Thread.currentThread().interrupt();
                throw new AssertionError("Fixture worker was interrupted", failure);
            }
        }
    }

    /** Distinct physical transfer and recovery selection boundaries. */
    enum Point
    {
        /** The real guard and scratch file are open, and the body has not yet been consumed. */
        READING,
        /** A prefix has been written to the real spool; the rest of the request body has not been read. */
        PARTIALLY_WRITTEN,
        /** The provider has published but the application has not yet finalized metadata. */
        PUBLISHED,
        /** Recovery has selected this particular attempt but has not yet taken its guard. */
        CLEANUP_SELECTED
    }

    /**
     * A single attempt's timing control.
     * @param attempt exact journal id
     * @param point interleaving boundary
     */
    private record Site(UUID attempt, Point point)
    {
    }

    /** Auto-close always releases the worker before the enclosing executor is joined. */
    final class Pause implements AutoCloseable
    {
        /** Exact one-shot registration. */
        private final Site site;
        /** Confirms the specific execution boundary has been reached. */
        private final CountDownLatch arrived = new CountDownLatch(1);
        /** Controlled by the test, independently of arrival. */
        private final CountDownLatch release = new CountDownLatch(1);

        private Pause(Site site)
        {
            this.site = site;
        }

        void awaitArrival() throws InterruptedException
        {
            assertTrue(arrived.await(10, TimeUnit.SECONDS), () -> "Did not reach " + site.point());
        }

        @Override
        public void close()
        {
            pauses.remove(site, this);
            release.countDown();
        }
    }

    /** Bypasses an ordinary storage-failure handler to simulate loss at an exact journal boundary. */
    static final class WorkerStopped extends Error
    {
    }
}

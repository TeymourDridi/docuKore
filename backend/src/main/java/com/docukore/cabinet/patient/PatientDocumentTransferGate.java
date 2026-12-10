package com.docukore.cabinet.patient;

import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/** Bounded local request execution and prompt cooperative cancellation. Neither is proof of settlement. */
@Component
final class PatientDocumentTransferGate
{
    /** Bounds scratch writers, validators and provider transfers together, not original length. */
    private final Semaphore capacity = new Semaphore(4);
    /** Only the request owning a slot may remove it. */
    private final ConcurrentHashMap<UUID, Writer> writers = new ConcurrentHashMap<>();
    /** Same-process protected streams eligible for prompt cancellation. */
    private final ConcurrentHashMap<UUID, Set<InputStream>> readers = new ConcurrentHashMap<>();

    Writer admit(UUID attempt)
    {
        if (!capacity.tryAcquire())
        {
            throw new PatientDocumentFailure("DOCUMENT_UPLOAD_BUSY", 503);
        }
        var writer = new Writer(attempt);
        if (writers.putIfAbsent(attempt, writer) != null)
        {
            capacity.release();
            throw new PatientDocumentFailure("DOCUMENT_UPLOAD_PENDING", 409);
        }
        return writer;
    }

    void cancel(UUID attempt)
    {
        var writer = writers.get(attempt);
        if (writer != null)
        {
            writer.cancelled = true;
        }
    }

    /** Held by one request until its actual transfer returns, never by a JDBC connection. */
    final class Writer implements AutoCloseable
    {
        /** Attempt claimed by this request. */
        private final UUID id;
        /** A blocked provider or socket is not considered stopped on setting this flag. */
        private volatile boolean cancelled;

        private Writer(UUID id)
        {
            this.id = id;
        }

        void check()
        {
            if (cancelled)
            {
                throw new PatientDocumentFailure("DOCUMENT_DELETION_PENDING", 409);
            }
        }

        @Override
        public void close()
        {
            if (writers.remove(id, this))
            {
                capacity.release();
            }
        }
    }

    InputStream track(UUID id, InputStream original)
    {
        var tracked = new java.io.FilterInputStream(original)
        {
            @Override
            public void close() throws java.io.IOException
            {
                try
                {
                    super.close();
                } finally
                {
                    readers.computeIfPresent(id, (key, streams) ->
                    {
                        streams.remove(this);
                        return streams.isEmpty() ? null : streams;
                    });
                }
            }
        };
        readers.compute(id, (key, current) ->
        {
            var streams = current == null ? ConcurrentHashMap.<InputStream>newKeySet() : current;
            streams.add(tracked);
            return streams;
        });
        return tracked;
    }

    void closeReaders(UUID id)
    {
        var streams = readers.remove(id);
        if (streams != null)
        {
            for (var stream : streams)
            {
                try
                {
                    stream.close();
                } catch (java.io.IOException ignored)
                {
                    throw new PatientDocumentFailure("DOCUMENT_STORAGE_UNAVAILABLE", 503);
                }
            }
        }
    }
}

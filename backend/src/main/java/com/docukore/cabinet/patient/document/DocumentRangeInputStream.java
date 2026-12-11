package com.docukore.cabinet.patient.document;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BiFunction;

/** Bounded range body with sanitized late read failures and owned underlying transport. */
final class DocumentRangeInputStream extends FilterInputStream
{
    /** Remaining bytes in the authorized range. */
    private long remaining;
    /** The adapter owns the diagnostic boundary; file and multipart streams need only a safe exception. */
    private final BiFunction<String, Exception, DocumentStorageException> failure;

    DocumentRangeInputStream(InputStream input, long length)
    {
        this(input, length, (phase, original) ->
            new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE, original));
    }

    DocumentRangeInputStream(InputStream input, long length,
        BiFunction<String, Exception, DocumentStorageException> failure)
    {
        super(input);
        remaining = length;
        this.failure = failure;
    }

    @Override
    public int read()
    {
        byte[] single = new byte[1];
        return read(single, 0, 1) == -1 ? -1 : single[0] & 255;
    }

    @Override
    public int read(byte[] bytes, int offset, int length)
    {
        java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0)
        {
            return 0;
        }
        if (remaining == 0)
        {
            return -1;
        }
        int count;
        try
        {
            count = in.read(bytes, offset, (int) Math.min(length, remaining));
        } catch (IOException | RuntimeException original)
        {
            throw failure.apply("READ_BODY", original);
        }
        if (count == -1)
        {
            throw failure.apply("READ_BODY", ProtectedDocumentFiles.unavailable());
        }
        remaining -= count;
        return count;
    }

    @Override
    public long skip(long amount)
    {
        long skipped = 0;
        byte[] buffer = new byte[8192];
        while (skipped < amount && remaining > 0)
        {
            int count = read(buffer, 0, (int) Math.min(buffer.length, amount - skipped));
            if (count == -1)
            {
                break;
            }
            skipped += count;
        }
        return skipped;
    }

    @Override
    public int available()
    {
        if (remaining == 0)
        {
            return 0;
        }
        try
        {
            return (int) Math.min(remaining, in.available());
        } catch (IOException | RuntimeException original)
        {
            throw failure.apply("AVAILABLE_BODY", original);
        }
    }

    @Override
    public void mark(int readLimit)
    {
        // This range never supports mark/reset; do not call an untrusted transport method.
    }

    @Override
    public boolean markSupported()
    {
        return false;
    }

    @Override
    public synchronized void reset() throws IOException
    {
        throw new IOException("Document stream cannot be reset");
    }

    @Override
    public void close()
    {
        try
        {
            in.close();
        } catch (IOException | RuntimeException original)
        {
            throw failure.apply("CLOSE_BODY", original);
        }
    }
}

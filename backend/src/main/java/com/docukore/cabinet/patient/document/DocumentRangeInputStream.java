package com.docukore.cabinet.patient.document;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Bounded range body with sanitized late read failures and owned underlying transport. */
final class DocumentRangeInputStream extends FilterInputStream
{
    /** Remaining bytes in the authorized range. */
    private long remaining;

    DocumentRangeInputStream(InputStream input, long length)
    {
        super(input);
        remaining = length;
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
        try
        {
            int count = in.read(bytes, offset, (int) Math.min(length, remaining));
            if (count == -1)
            {
                throw ProtectedDocumentFiles.unavailable();
            }
            remaining -= count;
            return count;
        } catch (IOException exception)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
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
        } catch (IOException exception)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }
}

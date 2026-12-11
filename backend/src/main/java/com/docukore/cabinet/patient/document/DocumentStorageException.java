package com.docukore.cabinet.patient.document;

import java.io.IOException;

/** A public category with a renderable throwable graph containing no upstream data. */
public final class DocumentStorageException extends RuntimeException
{
    /** Fixed category without provider details. */
    private final Code code;
    /** In-memory evidence only; never part of serialization, bean accessors, or printable throwable chains. */
    private final transient Throwable originalFailure;

    public DocumentStorageException(Code code)
    {
        this(code, null);
    }

    DocumentStorageException(Code code, Throwable originalFailure)
    {
        super(switch (code)
        {
            case INVALID_DOCUMENT -> "Document content is invalid or unsupported";
            case LENGTH_MISMATCH -> "Document length does not match the transfer";
            case UNAVAILABLE -> "Document storage is unavailable";
            case WRITER_BUSY -> "Document writer has not settled";
            case SETTLEMENT_UNKNOWN -> "Document storage request outcome is unknown";
            case NOT_FOUND -> "Document content is unavailable";
            case INVALID_RANGE -> "Document range is invalid";
        }, null, false, true);
        this.code = code;
        this.originalFailure = originalFailure;
    }

    /**
     * Translates a protected stream failure without exposing its message or chain to a renderer.
     * @param original I/O failure held as private diagnostic evidence
     * @return stable unavailable category
     */
    public static DocumentStorageException unavailable(IOException original)
    {
        return new DocumentStorageException(Code.UNAVAILABLE, original);
    }

    Throwable originalFailure()
    {
        return originalFailure;
    }

    public Code code()
    {
        return code;
    }

    /** Stable categories for application-layer error translation. */
    public enum Code
    {
        /** Upload content is unsupported or invalid. */
        INVALID_DOCUMENT,
        /** Source byte count did not match the expected length. */
        LENGTH_MISMATCH,
        /** Protected storage operation could not be confirmed. */
        UNAVAILABLE,
        /** The physical writer or its local cleanup fence is busy. */
        WRITER_BUSY,
        /** No evidence settles the exact outstanding S3 mutation. */
        SETTLEMENT_UNKNOWN,
        /** The authorized original is absent. */
        NOT_FOUND,
        /** Requested byte range is invalid. */
        INVALID_RANGE
    }
}

package com.docukore.cabinet.patient.document;

/** Fixed safe failures; provider exceptions, source names and paths are deliberately not retained. */
public final class DocumentStorageException extends RuntimeException
{
    /** Fixed category without provider details. */
    private final Code code;

    public DocumentStorageException(Code code)
    {
        super(switch (code)
        {
            case INVALID_DOCUMENT -> "Document content is invalid or unsupported";
            case LENGTH_MISMATCH -> "Document length does not match the transfer";
            case UNAVAILABLE -> "Document storage is unavailable";
            case WRITER_BUSY -> "Document writer has not settled";
            case NOT_FOUND -> "Document content is unavailable";
            case INVALID_RANGE -> "Document range is invalid";
        });
        this.code = code;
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
        /** The physical writer or an outstanding provider operation has not settled. */
        WRITER_BUSY,
        /** The authorized original is absent. */
        NOT_FOUND,
        /** Requested byte range is invalid. */
        INVALID_RANGE
    }
}

package com.docukore.cabinet.patient.document;


import java.io.IOException;

/** Fixed, public-safe clinical document failure; never attaches a raw source/provider throwable. */
public final class PatientDocumentFailure extends RuntimeException
{
    /** Fixed public failure category. */
    private final String code;
    /** Intended HTTP status. */
    private final int status;
    /** Original length for an unsatisfied range, otherwise absent. */
    private final Long length;

    public PatientDocumentFailure(String code, int status)
    {
        this(code, status, null);
    }

    public PatientDocumentFailure(String code, int status, Long length)
    {
        super(code);
        this.code = code;
        this.status = status;
        this.length = length;
    }

    static PatientDocumentFailure storageUnavailable(IOException failure)
    {
        var unavailable = new PatientDocumentFailure("DOCUMENT_STORAGE_UNAVAILABLE", 503);
        unavailable.initCause(DocumentStorageException.unavailable(failure));
        return unavailable;
    }

    static PatientDocumentFailure interrupted(RuntimeException storage)
    {
        var interrupted = new PatientDocumentFailure("DOCUMENT_TRANSFER_INTERRUPTED", 503);
        interrupted.initCause(storage);
        return interrupted;
    }

    public String code()
    {
        return code;
    }

    public int status()
    {
        return status;
    }

    public Long length()
    {
        return length;
    }
}

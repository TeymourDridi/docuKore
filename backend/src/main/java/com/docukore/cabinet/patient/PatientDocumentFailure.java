package com.docukore.cabinet.patient;

/** Fixed, public-safe clinical document failure; never wraps source/provider diagnostics. */
final class PatientDocumentFailure extends RuntimeException
{
    /** Fixed public failure category. */
    private final String code;
    /** Intended HTTP status. */
    private final int status;
    /** Original length for an unsatisfied range, otherwise absent. */
    private final Long length;

    PatientDocumentFailure(String code, int status)
    {
        this(code, status, null);
    }

    PatientDocumentFailure(String code, int status, Long length)
    {
        super(code);
        this.code = code;
        this.status = status;
        this.length = length;
    }

    String code()
    {
        return code;
    }

    int status()
    {
        return status;
    }

    Long length()
    {
        return length;
    }
}

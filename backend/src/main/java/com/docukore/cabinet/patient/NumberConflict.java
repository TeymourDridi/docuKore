package com.docukore.cabinet.patient;

/** The existing cabinet-local patient number constraint rejected the number. */
public final class NumberConflict extends RuntimeException
{
    NumberConflict(RuntimeException failure)
    {
        super("Patient number conflict", failure);
    }
}

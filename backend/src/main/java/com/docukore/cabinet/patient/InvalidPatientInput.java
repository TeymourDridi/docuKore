package com.docukore.cabinet.patient;

/** Safe field category for invalid patient input, without its supplied value. */
public final class InvalidPatientInput extends RuntimeException
{
    /** Public contract field name, never a request value. */
    private final String field;

    InvalidPatientInput(String field)
    {
        super("Invalid patient input");
        this.field = field;
    }

    public String field()
    {
        return field;
    }
}

package com.docukore.cabinet.consultation;

/** Safe field category for invalid consultation input, without its supplied value. */
public final class InvalidConsultationInput extends RuntimeException
{
    /** Public contract field name, never a request value. */
    private final String field;

    InvalidConsultationInput(String field)
    {
        super("Invalid consultation input");
        this.field = field;
    }

    public String field()
    {
        return field;
    }
}

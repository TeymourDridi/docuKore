package com.docukore.cabinet.patient.medical;

/** Invalid medical information; carries a public field key but never the rejected value. */
public final class InvalidMedicalInformationInput extends RuntimeException
{
    /** Public field key, or null for an unknown property. */
    private final String field;

    InvalidMedicalInformationInput(String field)
    {
        super("Invalid patient medical information");
        this.field = field;
    }

    public String field()
    {
        return field;
    }
}

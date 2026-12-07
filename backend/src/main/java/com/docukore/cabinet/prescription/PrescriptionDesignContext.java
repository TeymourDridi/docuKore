package com.docukore.cabinet.prescription;

/**
 * The current doctor's reusable design context; never includes patient or consultation data.
 *
 * @param savedDesign saved layout, or null before the first save
 * @param doctorFullName exact nonblank account display name, or null when unavailable
 */
public record PrescriptionDesignContext(PrescriptionLayout savedDesign, String doctorFullName)
{
    @Override
    public String toString()
    {
        return "PrescriptionDesignContext[redacted]";
    }
}

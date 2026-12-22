package com.docukore.cabinet.patient.medical;

/** Reaction severity of a recorded allergy; UNKNOWN does not mean the patient has no allergy. */
public enum ReactionSeverity
{
    /** Severity is not known for this recorded allergy. */
    UNKNOWN,
    /** Mild reaction. */
    MILD,
    /** Moderate reaction. */
    MODERATE,
    /** Severe reaction. */
    SEVERE,
    /** Life-threatening reaction. */
    LIFE_THREATENING
}

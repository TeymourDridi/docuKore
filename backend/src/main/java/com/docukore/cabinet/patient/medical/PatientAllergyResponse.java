package com.docukore.cabinet.patient.medical;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Persisted patient allergy; verification is displayed, never inferred or edited here.
 *
 * @param id allergy identity
 * @param patientId owning patient
 * @param allergenType category
 * @param allergenName recorded name
 * @param reactionSeverity reaction severity, including unknown severity for a recorded allergy
 * @param reactionDescription optional reaction text
 * @param onsetDate optional calendar date
 * @param isActive whether the record is active
 * @param notes optional additional notes
 * @param verifiedBy existing verification actor, if present
 * @param verifiedAt existing verification instant, if present
 * @param createdAt original recording instant
 * @param updatedAt most recent effective edit, initially the creation instant
 */
public record PatientAllergyResponse(UUID id, UUID patientId, AllergenType allergenType, String allergenName,
                                     ReactionSeverity reactionSeverity, String reactionDescription,
                                     LocalDate onsetDate, boolean isActive, String notes, UUID verifiedBy,
                                     Instant verifiedAt, Instant createdAt, Instant updatedAt)
{
    @Override
    public String toString()
    {
        return "PatientAllergyResponse[redacted]";
    }
}

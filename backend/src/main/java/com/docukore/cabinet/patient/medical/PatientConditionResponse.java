package com.docukore.cabinet.patient.medical;

import java.time.Instant;
import java.util.UUID;

/**
 * Persisted patient-level chronic condition, independent of consultations and medical alerts.
 *
 * @param id condition identity
 * @param patientId owning patient
 * @param conditionName recorded name
 * @param note optional short note
 * @param isActive whether the record is active
 * @param createdAt original recording instant
 * @param updatedAt most recent effective edit, initially the creation instant
 */
public record PatientConditionResponse(UUID id, UUID patientId, String conditionName, String note,
                                       boolean isActive, Instant createdAt, Instant updatedAt)
{
    @Override
    public String toString()
    {
        return "PatientConditionResponse[redacted]";
    }
}

package com.docukore.cabinet.consultation;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import java.time.Instant;
import java.util.UUID;

/**
 * Persisted consultation representation used by creation, editing and history.
 *
 * @param id the consultation UUID
 * @param patientId the UUID of its patient
 * @param consultationDate the actual consultation instant
 * @param note the optional recorded note, or null
 * @param createdAt the time the consultation record was created
 * @param updatedAt the time the consultation record was last modified
 * @param clinicalFields optional clinical values serialized as top-level properties
 */
public record ConsultationResponse(UUID id, UUID patientId, Instant consultationDate, String note,
                                   Instant createdAt, Instant updatedAt,
                                   @JsonUnwrapped ConsultationClinicalFields clinicalFields)
{
    public ConsultationResponse
    {
        if (clinicalFields == null)
        {
            clinicalFields = ConsultationClinicalFields.EMPTY;
        }
    }

    @Override
    public String toString()
    {
        return "ConsultationResponse[redacted]";
    }
}

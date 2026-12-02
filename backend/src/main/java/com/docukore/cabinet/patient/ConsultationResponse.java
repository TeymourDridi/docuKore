package com.docukore.cabinet.patient;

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
 */
public record ConsultationResponse(UUID id, UUID patientId, Instant consultationDate, String note,
                                   Instant createdAt, Instant updatedAt)
{
    @Override
    public String toString()
    {
        return "ConsultationResponse[redacted]";
    }
}

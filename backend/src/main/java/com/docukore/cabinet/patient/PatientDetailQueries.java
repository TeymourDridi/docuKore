package com.docukore.cabinet.patient;

import java.util.Optional;
import java.util.UUID;

/** Cabinet-scoped scalar patient detail fragment for the existing patient repository. */
public interface PatientDetailQueries
{
    /**
     * Reads persisted detail inside an already authorized, joined tenant transaction.
     *
     * @param patientId the requested patient UUID, bound as a query value
     * @return the public detail, or empty when the patient is absent from the authorized cabinet
     */
    Optional<PatientDetailResponse> findDetail(UUID patientId);

    /**
     * Replaces the selected contact with its new display literal, retaining the original as history.
     * Requires the same lookup key and a locked patient inside the authorized write transaction.
     *
     * @param patientId the locked patient's UUID
     * @param literal the replacement formatting exactly as supplied
     * @param normalized the validated lookup key for the replacement
     * @return true if the selected contact was updated, false if none is current or its lookup key differs
     */
    boolean reformatSelectedPhone(UUID patientId, String literal, String normalized);
}

package com.docukore.cabinet.patient;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * Consultation input. Only the route supplies the patient identifier.
 *
 * @param fields the supplied JSON properties
 */
public record CreateConsultationRequest(ConsultationRequestFields fields)
{
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public CreateConsultationRequest
    {
    }

    @Override
    public String toString()
    {
        return "CreateConsultationRequest[redacted]";
    }
}

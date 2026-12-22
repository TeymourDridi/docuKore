package com.docukore.cabinet.consultation;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * Presence-aware consultation PATCH document; identifiers and record timestamps are not editable.
 *
 * @param fields the supplied JSON properties, including explicit null values
 */
public record UpdateConsultationRequest(ConsultationRequestFields fields)
{
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public UpdateConsultationRequest
    {
    }

    @Override
    public String toString()
    {
        return "UpdateConsultationRequest[redacted]";
    }
}

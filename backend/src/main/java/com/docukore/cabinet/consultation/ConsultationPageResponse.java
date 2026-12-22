package com.docukore.cabinet.consultation;

import java.util.List;

/**
 * A bounded patient history page, independent of Spring's internal pagination representation.
 *
 * @param content the consultations ordered by encounter time and UUID, descending
 * @param page the zero-based requested page
 * @param size the requested page size
 * @param totalElements the total consultations for the requested patient
 * @param totalPages the total matching pages, zero for an empty history
 */
public record ConsultationPageResponse(List<ConsultationResponse> content, int page, int size,
                                       long totalElements, int totalPages)
{
    public ConsultationPageResponse
    {
        content = List.copyOf(content);
    }
}

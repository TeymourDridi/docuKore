package com.docukore.cabinet.patient.document;

import java.util.List;

/**
 * Stable bounded document listing.
 * @param items public metadata page
 * @param page zero-based requested page
 * @param size requested page size
 * @param totalElements matching metadata rows
 * @param totalPages number of matching pages
 */
record PatientDocumentPageResponse(List<PatientDocumentResponse> items, int page, int size,
                                   long totalElements, long totalPages)
{
}

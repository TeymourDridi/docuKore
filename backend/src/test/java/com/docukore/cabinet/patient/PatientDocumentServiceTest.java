package com.docukore.cabinet.patient;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Pure metadata and HTTP range boundary regressions. */
class PatientDocumentServiceTest
{
    @Test
    void rangesSupportOpenEndedAndSuffixWithoutOverflow()
    {
        assertEquals(new PatientDocumentService.ByteRange(10, 90, true),
            PatientDocumentService.range("bytes=10-", 100));
        assertEquals(new PatientDocumentService.ByteRange(90, 10, true),
            PatientDocumentService.range("bytes=-10", 100));
        assertEquals(new PatientDocumentService.ByteRange(0, 100, true),
            PatientDocumentService.range("bytes=0-9223372036854775807", 100));
        assertEquals(new PatientDocumentService.ByteRange(0, Long.MAX_VALUE, false),
            PatientDocumentService.range(null, Long.MAX_VALUE));
    }

    @Test
    void invalidAndMultipleRangesDoNotBecomeFullSuccessfulResponses()
    {
        for (String value : new String[]{"bytes=100-", "bytes=-0", "bytes=9-8", "bytes=0-1,3-4", "bad"})
        {
            assertThrows(PatientDocumentFailure.class, () -> PatientDocumentService.range(value, 100));
        }
    }

    @Test
    void filenameProvenanceRejectsPathsAndControlsButPreservesArabic()
    {
        assertEquals("سجل médical.pdf", PatientDocumentUploadService.filename("سجل médical.pdf"));
        for (String value : new String[]{"../test.pdf", "C:\\test.pdf", "bad\n.pdf", "x".repeat(256)})
        {
            assertThrows(PatientDocumentFailure.class, () -> PatientDocumentUploadService.filename(value));
        }
    }

    @Test
    void reservationMetadataRequiresSupportedTypeAndPositiveDeclaredLength()
    {
        assertEquals("image/png", PatientDocumentUploadService.validateReservation(
            "fictional.png", "image/png", 12L));
        assertThrows(PatientDocumentFailure.class, () -> PatientDocumentUploadService.validateReservation(
            "fictional.png", "image/jpeg", 12L));
        assertThrows(PatientDocumentFailure.class, () -> PatientDocumentUploadService.validateReservation(
            "fictional.png", "image/png", 0L));
    }
}

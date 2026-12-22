package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.DocumentFailureProjection;
import com.docukore.cabinet.patient.document.DocumentStorageException;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void cancelledReaderKeepsCloseOriginButNeverItsStorageMessage()
    {
        var gate = new PatientDocumentTransferGate();
        var document = UUID.randomUUID();
        var privateMessage = "fictional-private-reader.pdf";
        gate.track(document, new ByteArrayInputStream(new byte[0])
        {
            @Override
            public void close() throws IOException
            {
                throw new IOException(privateMessage);
            }
        });
        var failure = assertThrows(PatientDocumentFailure.class, () -> gate.closeReaders(document));
        assertEquals("DOCUMENT_STORAGE_UNAVAILABLE", failure.code());
        assertEquals(503, failure.status());
        var projected = DocumentFailureProjection.render(failure);
        assertTrue(projected.contains("java.io.IOException"));
        assertFalse(projected.contains(privateMessage));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void interruptedStreamKeepsOriginalAndNeverAppendsJsonToCommittedBytes(boolean commit, boolean adapter)
        throws IOException
    {
        UUID patient = UUID.randomUUID();
        UUID document = UUID.randomUUID();
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        var input = new java.io.InputStream()
        {
            private boolean sent;

            @Override
            public int read() throws IOException
            {
                throw new AssertionError("Expected a bounded block read");
            }

            @Override
            public int read(byte[] bytes, int offset, int count) throws IOException
            {
                if (!sent)
                {
                    sent = true;
                    bytes[offset] = 42;
                    return 1;
                }
                if (commit)
                {
                    response.flushBuffer();
                }
                var original = new IOException("fictional-private-stream.pdf");
                if (adapter)
                {
                    throw com.docukore.cabinet.patient.document.DocumentStorageException.unavailable(original);
                }
                throw original;
            }

            @Override
            public void close()
            {
                closed.set(true);
            }
        };
        var documents = org.mockito.Mockito.mock(PatientDocumentService.class);
        var metadata = new PatientDocumentResponse(document, patient, null, "fictional.pdf", "application/pdf",
            2, null, null, null, null, true);
        var trace = new PatientDocumentDiagnostics("OPEN_STREAM", UUID.randomUUID(), UUID.randomUUID(), patient);
        trace.document = document;
        org.mockito.Mockito.when(documents.open(patient, document, null, false)).thenReturn(
            new PatientDocumentService.Opened(metadata, new PatientDocumentService.ByteRange(0, 2, false),
                input, trace));
        var controller = new PatientDocumentController(documents, null, null, null);
        try (var logs = com.docukore.support.AuditFailureLogCapture.open())
        {
            if (commit)
            {
                var failure = assertThrows(PatientDocumentFailure.class,
                    () -> controller.content(patient, document, null, response));
                assertEquals("DOCUMENT_TRANSFER_INTERRUPTED", failure.code());
                org.junit.jupiter.api.Assertions.assertSame(failure, assertThrows(PatientDocumentFailure.class,
                    () -> new PatientDocumentErrors().documentFailure(failure, response)));
                assertTrue(response.isCommitted());
                assertEquals(200, response.getStatus());
                org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[]{42}, response.getContentAsByteArray());
                assertEquals(2, response.getContentLength());
            } else
            {
                var failure = assertThrows(RuntimeException.class,
                    () -> controller.content(patient, document, null, response));
                var errors = new PatientDocumentErrors();
                var envelope = adapter
                    ? errors.documentStorageFailure(assertInstanceOf(DocumentStorageException.class, failure))
                    : errors.documentFailure(assertInstanceOf(PatientDocumentFailure.class, failure), response);
                assertEquals(503, envelope.getStatusCode().value());
                assertEquals("DOCUMENT_STORAGE_UNAVAILABLE", envelope.getBody().code());
                String message = adapter ? "Document storage is unavailable."
                    : "Document operation could not be completed.";
                assertEquals(message, envelope.getBody().message());
                assertTrue(DocumentFailureProjection.render(failure).contains("java.io.IOException"));
                assertEquals(0, response.getContentAsByteArray().length);
                org.junit.jupiter.api.Assertions.assertNull(response.getHeader("Content-Disposition"));
            }
            assertTrue(closed.get());
            var event = logs.event(null, "DOCUMENT_TRANSFER_INTERRUPTED", "stage=READ_STREAM", document.toString(),
                commit ? "RESPONSE_COMMITTED" : "BEFORE_RESPONSE_COMMIT", "java.io.IOException");
            assertFalse(event.getFormattedMessage().contains("fictional-private-stream.pdf"));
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

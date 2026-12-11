package com.docukore.audit;

import com.docukore.cabinet.patient.document.DocumentFailureProjection;
import com.docukore.support.AuditFailureLogCapture;
import org.hibernate.Session;
import org.hibernate.Transaction;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A document audit failure follows the same driver-data boundary as the document write itself. */
class DocumentAuditFailureTest
{
    @Test
    void preservesOriginalDriverFramesAndStateWithoutPrintingRejectedDocumentFields()
    {
        var event = new AuditEvent(UUID.randomUUID(), UUID.randomUUID(), "document", UUID.randomUUID(), "CREATE",
            UUID.randomUUID(), "DOCTOR", OffsetDateTime.now());
        var session = mock(Session.class);
        when(session.getTransaction()).thenReturn(mock(Transaction.class));
        String excluded = "fictional-audit-original.pdf";
        var original = new SQLException("Rejected document " + excluded, "23514", 17);
        try (var logs = AuditFailureLogCapture.open())
        {
            var failure = AuditInsertDiagnostics.rejected(session, event, "fictional_schema", "INSERT INTO audit_logs",
                "EXECUTE", "JDBC failure", original);
            var message = logs.event(null, "AUDIT_INSERT_FAILED", "sqlState=23514", "vendorCode=17",
                "DocumentAuditFailureTest", "entityId=" + event.entityId(), "stage=EXECUTE");
            var printable = new StringWriter();
            failure.printStackTrace(new PrintWriter(printable));
            assertFalse((message.getFormattedMessage() + printable).contains(excluded));
            assertTrue(DocumentFailureProjection.render(failure).contains("sqlState=23514"));
        }
    }
}

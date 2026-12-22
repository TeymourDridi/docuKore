package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.DocumentFailureProjection;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Candidate;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Provider;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.ProviderCall;
import com.docukore.cabinet.patient.document.PatientDocumentPersistenceFailure;
import com.docukore.cabinet.patient.PatientDeletionRepository;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.tenant.TenantContext;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceException;
import org.hibernate.jdbc.ReturningWork;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.MDC;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** Real repository statements with a failing JDBC boundary. No storage, server or transaction infrastructure. */
class PatientDocumentPersistenceTest
{
    private static final String FILE = "fictional-confidential.pdf";
    private static final String KEY = "fictional-private/storage-path";
    private static final String HANDLE = "fictional-opaque-handle";
    private static final String TOKEN = "fictional-credential-value";
    private static final String URL = "https://fiction.invalid/signed?x=private";

    @Test
    void failedInsertKeepsSafePostgresEvidenceWithoutPrintingRejectedRowOrPrivateFields()
        throws SQLException
    {
        var cabinet = UUID.randomUUID();
        var patient = UUID.randomUUID();
        var actor = UUID.randomUUID();
        var document = UUID.randomUUID();
        var reservation = UUID.randomUUID();
        var request = UUID.randomUUID().toString();
        var primary = "new row for relation \"patient_documents\" violates check constraint "
            + "\"patient_documents_size_check\"";
        var driver = postgres(primary, "patient_documents", "file_size_bytes", "patient_documents_size_check",
            "Failing row contains (" + FILE + "," + KEY + "," + HANDLE + ").");
        driver.addSuppressed(new IllegalStateException(URL));
        var next = new SQLException("deadlock detected", "40P01", 17);
        driver.setNextException(next);
        next.setNextException(postgres("password=" + TOKEN, KEY, FILE, HANDLE, URL));
        var candidate = new Candidate(Provider.S3, KEY, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var factory = mock(EntityManagerFactory.class);
        var statement = bind(factory);
        when(statement.executeUpdate()).thenThrow(driver);
        var repository = new PatientDocumentRepository(new PatientDocumentPersistence(factory));
        String previous = MDC.get("requestId");
        MDC.put("requestId", request);
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::isPresent).thenReturn(true);
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn("fictional_tenant");
            var failure = assertThrows(PersistenceException.class, () -> repository.insert(document, patient, null,
                reservation, FILE, "application/pdf", 100L, "OTHER", actor, candidate));
            var envelope = assertInstanceOf(PatientDocumentPersistenceFailure.class, failure);
            assertTrue(DocumentFailureProjection.render(envelope).contains("deadlock detected"));
            assertEquals("Document persistence is unavailable", envelope.getMessage());
            assertNull(envelope.getCause());
            var event = logs.event(request, "DOCUMENT_PERSISTENCE_FAILED", "cabinetId=" + cabinet,
                "schema=fictional_tenant", "INSERT INTO", document.toString(), patient.toString(), actor.toString(),
                reservation.toString(), "sqlState=23514", "constraint=patient_documents_size_check",
                "column=file_size_bytes", "message=" + primary, "sqlState=40P01", "vendorCode=17", "deadlock detected");
            assertNull(event.getThrowableProxy());
            assertTrue(event.getFormattedMessage().contains("PatientDocumentPersistenceTest"));
            var printable = new StringWriter();
            envelope.printStackTrace(new PrintWriter(printable));
            for (String excluded : new String[]{FILE, KEY, HANDLE, TOKEN, URL})
            {
                assertFalse((printable + event.getFormattedMessage()
                    + DocumentFailureProjection.render(envelope)).contains(excluded));
            }
        } finally
        {
            if (previous == null)
            {
                MDC.remove("requestId");
            } else
            {
                MDC.put("requestId", previous);
            }
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void failedAcknowledgementNeverRendersAHandleEvenWhenItLooksLikeABusinessUuid() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var statement = bind(factory);
        UUID attempt = UUID.randomUUID();
        String handle = UUID.randomUUID().toString();
        when(statement.executeUpdate()).thenThrow(new SQLException("returned handle=" + handle, "23514", 4));
        var journal = new PatientDocumentAttemptRepository(new PatientDocumentPersistence(factory));
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::getSchemaName).thenReturn("fictional_tenant");
            var failure = assertThrows(PatientDocumentPersistenceFailure.class, () -> journal.acknowledge(attempt,
                new ProviderCall("UPLOAD_PART", handle, 3), handle));
            var event = logs.event(null, "DOCUMENT_PERSISTENCE_FAILED", "multipart_upload_id", attempt.toString(),
                "sqlState=23514", "vendorCode=4");
            assertFalse((event.getFormattedMessage() + DocumentFailureProjection.render(failure)).contains(handle));
            assertNull(event.getThrowableProxy());
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void clinicalDeletionUsesTheSameProtectionAndKeepsItsPublicFailure()
        throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var statement = bind(factory);
        var driver = new SQLException("canceling statement due to lock timeout", "55P03", 9);
        when(statement.executeUpdate()).thenThrow(driver);
        UUID patient = UUID.randomUUID();
        var repository = new PatientDeletionRepository(new PatientDocumentPersistence(factory));
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::isPresent).thenReturn(true);
            tenant.when(TenantContext::getSchemaName).thenReturn("fictional_tenant");
            tenant.when(TenantContext::requireCabinetId).thenReturn(UUID.randomUUID());
            var failure = assertThrows(PatientDocumentPersistenceFailure.class,
                () -> repository.deletePatient(patient));
            assertTrue(DocumentFailureProjection.render(failure).contains(driver.getMessage()));
            assertEquals("Record deletion persistence is unavailable", failure.getMessage());
            logs.event(null, "DOCUMENT_PERSISTENCE_FAILED", "DELETE FROM", patient.toString(), "sqlState=55P03",
                "vendorCode=9", driver.getMessage());
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    private static PreparedStatement bind(EntityManagerFactory factory) throws SQLException
    {
        var manager = mock(EntityManager.class);
        var session = mock(Session.class);
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(manager.isJoinedToTransaction()).thenReturn(true);
        when(manager.unwrap(Session.class)).thenReturn(session);
        when(session.doReturningWork(any())).thenAnswer(call -> call.<ReturningWork<?>>getArgument(0)
            .execute(connection));
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        TransactionSynchronizationManager.bindResource(factory, new EntityManagerHolder(manager));
        return statement;
    }

    private static SQLException postgres(String message, String table, String column, String constraint, String detail)
    {
        return new PSQLException(new ServerErrorMessage(String.join("\0", "SERROR", "C23514", "M" + message,
            "t" + table, "c" + column, "n" + constraint, "D" + detail, "")));
    }
}

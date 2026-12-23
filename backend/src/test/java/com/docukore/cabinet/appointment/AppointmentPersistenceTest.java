package com.docukore.cabinet.appointment;

import ch.qos.logback.classic.Level;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.identity.CurrentAccount;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.MDC;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** Unit tests for AppointmentPersistence joined-session execution, isolation enforcement and SQL translation. */
class AppointmentPersistenceTest
{
    /** Fictional tenant schema for isolated persistence boundary assertions. */
    private static final String SCHEMA = "tenant_fictional_agenda";

    @Test
    void rejectsMissingTenantContextOrMissingJoinedSessionBeforeJdbcExecution()
    {
        var factory = mock(EntityManagerFactory.class);
        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));

        assertThrows(IllegalStateException.class, repository::timeZone);

        UUID cabinet = UUID.randomUUID();
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);
            assertThrows(IllegalStateException.class, repository::timeZone);
        }
    }

    @Test
    void translatesNamedOverlapInsideDoReturningWorkAndPreservesOriginalCause() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        var overlap = new PSQLException(new ServerErrorMessage(String.join("\0",
            "SERROR", "C23P01", "Mconflicting key value violates exclusion constraint",
            "s" + SCHEMA, "tappointments", "nappointments_no_overlap", "")));
        when(statement.executeUpdate()).thenThrow(overlap);

        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));
        Instant start = Instant.parse("2026-12-10T09:00:00Z");
        var row = new AppointmentRow(UUID.randomUUID(), UUID.randomUUID(), null, null, null, null,
            start, start.plusSeconds(1800), 30, AppointmentStatus.SCHEDULED, null, null, null, 1, start, start,
            UUID.randomUUID(), UUID.randomUUID());

        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(UUID.randomUUID());
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            var conflict = assertThrows(AppointmentConflict.class, () -> repository.insert(row));
            assertSame(overlap, conflict.getCause());
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void passesUnquotedTenantSchemaToConflictClassifierWhileQuotingSqlIdentifiers() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        var persistence = new AppointmentPersistence(factory);

        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(UUID.randomUUID());
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            assertEquals('"' + SCHEMA + '"', persistence.schema());

            var unquotedOverlap = new PSQLException(new ServerErrorMessage(String.join("\0",
                "SERROR", "C23P01", "Mfictional overlap",
                "s" + SCHEMA, "tappointments", "nappointments_no_overlap", "")));
            when(statement.executeUpdate()).thenThrow(unquotedOverlap);
            var conflict = assertThrows(AppointmentConflict.class, () ->
                persistence.execute("APPOINTMENT_INSERT", statements ->
                {
                    try (var prepared = statements.prepareStatement(
                        "INSERT INTO " + persistence.schema() + ".appointments VALUES (?)"))
                    {
                        return prepared.executeUpdate();
                    }
                }));
            assertSame(unquotedOverlap, conflict.getCause());

            var quotedSchemaMismatch = new PSQLException(new ServerErrorMessage(String.join("\0",
                "SERROR", "C23P01", "Mfictional quoted schema mismatch",
                "s\"" + SCHEMA + "\"", "tappointments", "nappointments_no_overlap", "")));
            assertFalse(AppointmentConflictClassifier.isOverlapConflict(quotedSchemaMismatch, SCHEMA));
            org.mockito.Mockito.reset(statement);
            when(statement.executeUpdate()).thenThrow(quotedSchemaMismatch);
            var unavailable = assertThrows(AppointmentUnavailable.class, () ->
                persistence.execute("APPOINTMENT_INSERT", statements ->
                {
                    try (var prepared = statements.prepareStatement(
                        "INSERT INTO " + persistence.schema() + ".appointments VALUES (?)"))
                    {
                        return prepared.executeUpdate();
                    }
                }));
            assertSame(quotedSchemaMismatch, unavailable.getCause());
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void recordsExplicitStageAndSqlTemplateForMultiStatementAndQueryFailures() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var lockStatement = mock(PreparedStatement.class);
        var lockRows = mock(ResultSet.class);
        var checkStatement = mock(PreparedStatement.class);
        var checkRows = mock(ResultSet.class);
        var updateStatement = mock(PreparedStatement.class);
        var sqlFailure = new SQLException("canceling statement due to lock timeout", "55P03", 11);

        when(connection.prepareStatement(anyString())).thenAnswer(invocation ->
        {
            String sql = invocation.getArgument(0, String.class);
            if (sql.startsWith("SELECT time_zone"))
            {
                return lockStatement;
            }
            if (sql.startsWith("SELECT EXISTS"))
            {
                return checkStatement;
            }
            return updateStatement;
        });
        when(lockStatement.executeQuery()).thenReturn(lockRows);
        when(lockRows.next()).thenReturn(true);
        when(lockRows.getString("time_zone")).thenReturn(null);
        when(checkStatement.executeQuery()).thenReturn(checkRows);
        when(checkRows.next()).thenReturn(true);
        when(checkRows.getBoolean(1)).thenReturn(false);
        when(updateStatement.executeUpdate()).thenThrow(sqlFailure);

        UUID cabinet = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var account = mock(CurrentAccount.class);
        var authorization = mock(CabinetAuthorizationService.class);
        when(account.requireId()).thenReturn(actor);
        when(authorization.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
        when(authorization.isOwner(cabinet, actor)).thenReturn(true);

        var repository = repository(factory, account, authorization);
        String requestId = UUID.randomUUID().toString();
        String previousMdc = MDC.get("requestId");
        MDC.put("requestId", requestId);
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            var unavailable = assertThrows(AppointmentUnavailable.class,
                () -> repository.setTimeZone("UTC"));
            assertSame(sqlFailure, unavailable.getCause());

            var diagnostic = logs.event(requestId, "APPOINTMENT_JDBC_FAILED",
                "stage=TIME_ZONE_UPDATE",
                "cabinetId=" + cabinet,
                "schema=" + SCHEMA,
                "sqlState=55P03",
                "vendorCode=11",
                "UPDATE \"" + SCHEMA + "\".agenda_settings");
            assertEquals(Level.ERROR, diagnostic.getLevel());
            assertNotNull(diagnostic.getThrowableProxy());
        } finally
        {
            if (previousMdc == null)
            {
                MDC.remove("requestId");
            } else
            {
                MDC.put("requestId", previousMdc);
            }
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void recordsFirstAndIntermediateStatementStageAndSqlTemplateWhenEarlierStepFails() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var lockStatement = mock(PreparedStatement.class);
        var lockRows = mock(ResultSet.class);
        var relationStatement = mock(PreparedStatement.class);
        var relationRows = mock(ResultSet.class);
        var pendingStatement = mock(PreparedStatement.class);
        var lockTimeout = new SQLException("patient lock failed", "55P03", 7);
        var checkTimeout = new SQLException("erasure check failed", "57014", 8);

        when(connection.prepareStatement(anyString())).thenAnswer(invocation ->
        {
            String sql = invocation.getArgument(0, String.class);
            if (sql.startsWith("SELECT archived_at"))
            {
                return lockStatement;
            }
            if (sql.startsWith("SELECT pg_catalog.to_regclass"))
            {
                return relationStatement;
            }
            return pendingStatement;
        });

        UUID cabinet = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));
        String firstRequest = UUID.randomUUID().toString();
        String secondRequest = UUID.randomUUID().toString();
        String previousMdc = MDC.get("requestId");
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            MDC.put("requestId", firstRequest);
            when(lockStatement.executeQuery()).thenThrow(lockTimeout);
            var first = assertThrows(AppointmentUnavailable.class, () -> repository.lockPatient(patientId));
            assertSame(lockTimeout, first.getCause());
            logs.event(firstRequest, "APPOINTMENT_JDBC_FAILED",
                "stage=PATIENT_LOCK",
                "sqlState=55P03",
                "SELECT archived_at IS NOT NULL AS archived",
                "FROM \"" + SCHEMA + "\".patients");

            MDC.put("requestId", secondRequest);
            org.mockito.Mockito.reset(lockStatement);
            when(lockStatement.executeQuery()).thenReturn(lockRows);
            when(lockRows.next()).thenReturn(true);
            when(lockRows.getBoolean("archived")).thenReturn(false);
            when(relationStatement.executeQuery()).thenReturn(relationRows);
            when(relationRows.next()).thenReturn(true);
            when(relationRows.getBoolean(1)).thenReturn(true);
            when(pendingStatement.executeQuery()).thenThrow(checkTimeout);
            var second = assertThrows(AppointmentUnavailable.class, () -> repository.lockPatient(patientId));
            assertSame(checkTimeout, second.getCause());
            logs.event(secondRequest, "APPOINTMENT_JDBC_FAILED",
                "stage=PATIENT_ERASURE_CHECK",
                "sqlState=57014",
                "SELECT EXISTS (",
                "FROM \"" + SCHEMA + "\".patient_document_deletions");
        } finally
        {
            if (previousMdc == null)
            {
                MDC.remove("requestId");
            } else
            {
                MDC.put("requestId", previousMdc);
            }
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void enforcesReadCommittedOnlyWhereRequiredWhilePermittingRepeatableReadQueries() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_REPEATABLE_READ);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString("time_zone")).thenReturn("UTC");

        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(UUID.randomUUID());
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            assertEquals("UTC", repository.timeZone());
            assertThrows(IllegalStateException.class, repository::lockTimeZone);
            assertThrows(IllegalStateException.class, repository::lockConfiguredTimeZone);
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void mapsNamedColumnsForAppointmentRow() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var rowStatement = mock(PreparedStatement.class);
        var rowSet = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(rowStatement);

        UUID cabinet = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        UUID patientId = UUID.randomUUID();
        UUID createdBy = UUID.randomUUID();
        UUID updatedBy = UUID.randomUUID();
        Instant startsAt = Instant.parse("2026-12-10T09:00:00Z");
        Instant endsAt = Instant.parse("2026-12-10T09:45:00Z");
        Instant createdAt = Instant.parse("2026-12-01T08:00:00Z");
        Instant updatedAt = Instant.parse("2026-12-02T10:30:00Z");
        when(rowStatement.executeQuery()).thenReturn(rowSet);
        when(rowSet.next()).thenReturn(true, false);
        when(rowSet.getObject("appointment_id", UUID.class)).thenReturn(appointmentId);
        when(rowSet.getObject("patient_id", UUID.class)).thenReturn(patientId);
        when(rowSet.getString("patient_number")).thenReturn("P-00042");
        when(rowSet.getString("first_name")).thenReturn("Fictional");
        when(rowSet.getString("family_name")).thenReturn("Patient");
        when(rowSet.getString("phone")).thenReturn("+21671000111");
        when(rowSet.getObject("starts_at", java.time.OffsetDateTime.class))
            .thenReturn(java.time.OffsetDateTime.ofInstant(startsAt, java.time.ZoneOffset.UTC));
        when(rowSet.getObject("ends_at", java.time.OffsetDateTime.class))
            .thenReturn(java.time.OffsetDateTime.ofInstant(endsAt, java.time.ZoneOffset.UTC));
        when(rowSet.getInt("duration_minutes")).thenReturn(45);
        when(rowSet.getString("status")).thenReturn("CANCELLED");
        when(rowSet.getString("reason")).thenReturn("Fictional follow-up");
        when(rowSet.getString("notes")).thenReturn("Fictional scheduling note");
        when(rowSet.getString("cancellation_reason")).thenReturn("Fictional cancellation");
        when(rowSet.getLong("version")).thenReturn(3L);
        when(rowSet.getObject("created_at", java.time.OffsetDateTime.class))
            .thenReturn(java.time.OffsetDateTime.ofInstant(createdAt, java.time.ZoneOffset.UTC));
        when(rowSet.getObject("updated_at", java.time.OffsetDateTime.class))
            .thenReturn(java.time.OffsetDateTime.ofInstant(updatedAt, java.time.ZoneOffset.UTC));
        when(rowSet.getObject("created_by", UUID.class)).thenReturn(createdBy);
        when(rowSet.getObject("updated_by", UUID.class)).thenReturn(updatedBy);

        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            AppointmentRow mappedRow = repository.find(appointmentId);
            assertEquals(new AppointmentRow(appointmentId, patientId, "P-00042", "Fictional", "Patient",
                "+21671000111", startsAt, endsAt, 45, AppointmentStatus.CANCELLED, "Fictional follow-up",
                "Fictional scheduling note", "Fictional cancellation", 3L, createdAt, updatedAt,
                createdBy, updatedBy), mappedRow);
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    private static AppointmentRepository repository(EntityManagerFactory factory, CurrentAccount account,
        CabinetAuthorizationService authorization)
    {
        return new AppointmentRepository(new AppointmentPersistence(factory), account, authorization);
    }

    private static Connection bindJoinedSession(EntityManagerFactory factory, int isolation) throws SQLException
    {
        var manager = mock(EntityManager.class);
        var session = mock(Session.class);
        var connection = mock(Connection.class);
        when(manager.isJoinedToTransaction()).thenReturn(true);
        when(manager.unwrap(Session.class)).thenReturn(session);
        when(connection.getTransactionIsolation()).thenReturn(isolation);
        when(session.doReturningWork(any())).thenAnswer(invocation ->
            invocation.<ReturningWork<?>>getArgument(0).execute(connection));
        TransactionSynchronizationManager.bindResource(factory, new EntityManagerHolder(manager));
        return connection;
    }
}

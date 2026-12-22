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
        var row = new AppointmentRepository.Row(UUID.randomUUID(), UUID.randomUUID(), null, null, null, null,
            start, start.plusSeconds(1800), 30, AppointmentStatus.SCHEDULED, null, null, null, 1, start, start,
            UUID.randomUUID(), UUID.randomUUID());

        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(UUID.randomUUID());
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            var conflict = assertThrows(AppointmentRepository.Conflict.class, () -> repository.insert(row));
            assertSame(overlap, conflict.getCause());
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
        when(lockRows.getString(1)).thenReturn(null);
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

            var unavailable = assertThrows(AppointmentRepository.Unavailable.class,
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
    void enforcesReadCommittedOnlyWhereRequiredWhilePermittingRepeatableReadQueries() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_REPEATABLE_READ);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn("UTC");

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

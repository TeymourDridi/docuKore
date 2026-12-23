package com.docukore.cabinet.appointment;

import ch.qos.logback.classic.Level;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.access.Permission;
import com.docukore.identity.CurrentAccount;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for AgendaSettingsRepository readiness, single-lock timezone updates and authorization sequencing. */
class AgendaSettingsRepositoryTest
{
    /** Fictional tenant schema for isolated agenda-settings persistence boundary assertions. */
    private static final String SCHEMA = "tenant_fictional_settings";

    @Test
    void rejectsMissingTenantContextOrMissingJoinedSession()
    {
        var factory = mock(EntityManagerFactory.class);
        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));

        assertThrows(IllegalStateException.class, repository::requireReady);
        assertThrows(IllegalStateException.class, repository::timeZone);
        assertThrows(IllegalStateException.class, repository::lockTimeZone);
        assertThrows(IllegalStateException.class, repository::lockConfiguredTimeZone);
        assertThrows(IllegalStateException.class, () -> repository.setTimeZone("UTC"));

        UUID cabinet = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var account = mock(CurrentAccount.class);
        var authorization = mock(CabinetAuthorizationService.class);
        when(account.requireId()).thenReturn(actor);
        when(authorization.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
        when(authorization.isOwner(cabinet, actor)).thenReturn(true);
        when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(true);
        var authorized = repository(factory, account, authorization);

        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            assertThrows(IllegalStateException.class, authorized::requireReady);
            assertThrows(IllegalStateException.class, authorized::timeZone);
            assertThrows(IllegalStateException.class, authorized::lockTimeZone);
            assertThrows(IllegalStateException.class, authorized::lockConfiguredTimeZone);
            assertThrows(IllegalStateException.class, () -> authorized.setTimeZone("UTC"));
        }
    }

    @Test
    void readinessPassesWhenCatalogCheckIsTrueAndFailsClosedOtherwise() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_REPEATABLE_READ);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);

        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));
        UUID cabinet = UUID.randomUUID();
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            when(rows.next()).thenReturn(true);
            when(rows.getBoolean(1)).thenReturn(true);
            repository.requireReady();
            verify(statement).setString(1, SCHEMA);
            verify(statement).setString(2, SCHEMA);

            when(rows.next()).thenReturn(true);
            when(rows.getBoolean(1)).thenReturn(false);
            assertThrows(AppointmentUnavailable.class, repository::requireReady);

            when(rows.next()).thenReturn(false);
            assertThrows(AppointmentUnavailable.class, repository::requireReady);
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void readsUnsetAndConfiguredTimeZoneAndRequiresSetupWhenLockingConfigured() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);

        var repository = repository(factory, mock(CurrentAccount.class), mock(CabinetAuthorizationService.class));
        UUID cabinet = UUID.randomUUID();
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            when(rows.next()).thenReturn(true);
            when(rows.getString("time_zone")).thenReturn(null);
            assertNull(repository.timeZone());
            assertNull(repository.lockTimeZone());
            assertThrows(AppointmentSetupRequired.class, repository::lockConfiguredTimeZone);

            when(rows.getString("time_zone")).thenReturn("Africa/Tunis");
            assertEquals("Africa/Tunis", repository.timeZone());
            assertEquals("Africa/Tunis", repository.lockTimeZone());
            assertEquals("Africa/Tunis", repository.lockConfiguredTimeZone());

            when(rows.next()).thenReturn(false);
            assertThrows(AppointmentUnavailable.class, repository::timeZone);
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void enforcesReadCommittedOnlyOnLockingAndWriteOperations() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_REPEATABLE_READ);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString("time_zone")).thenReturn("UTC");

        UUID cabinet = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var account = mock(CurrentAccount.class);
        var authorization = mock(CabinetAuthorizationService.class);
        when(account.requireId()).thenReturn(actor);
        when(authorization.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
        when(authorization.isOwner(cabinet, actor)).thenReturn(true);
        when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(true);

        var repository = repository(factory, account, authorization);
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            assertEquals("UTC", repository.timeZone());
            assertThrows(IllegalStateException.class, repository::lockTimeZone);
            assertThrows(IllegalStateException.class, repository::lockConfiguredTimeZone);
            assertThrows(IllegalStateException.class, () -> repository.setTimeZone("Europe/Paris"));
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void setTimeZoneLocksSingletonRowOnceSupportsInitialSetupCorrectionNoOpAndRejectsLockedAgenda()
        throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var lockStatement = mock(PreparedStatement.class);
        var lockRows = mock(ResultSet.class);
        var checkStatement = mock(PreparedStatement.class);
        var checkRows = mock(ResultSet.class);
        var updateStatement = mock(PreparedStatement.class);

        when(connection.prepareStatement(anyString())).thenAnswer(invocation ->
        {
            String sql = invocation.getArgument(0, String.class);
            if (sql.startsWith("SELECT time_zone"))
            {
                assertTrue(sql.contains("FOR UPDATE"));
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
        when(checkStatement.executeQuery()).thenReturn(checkRows);
        when(checkRows.next()).thenReturn(true);
        when(updateStatement.executeUpdate()).thenReturn(1);

        UUID cabinet = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var account = mock(CurrentAccount.class);
        var authorization = mock(CabinetAuthorizationService.class);
        when(account.requireId()).thenReturn(actor);
        when(authorization.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
        when(authorization.isOwner(cabinet, actor)).thenReturn(true);
        when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(true);

        var repository = repository(factory, account, authorization);
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            // Initial setup: single FOR UPDATE lock, no appointments, updates singleton.
            when(lockRows.getString("time_zone")).thenReturn(null);
            when(checkRows.getBoolean(1)).thenReturn(false);
            var initial = repository.setTimeZone("Africa/Tunis");
            assertNull(initial.previous());
            assertEquals("Africa/Tunis", initial.selected());
            assertTrue(initial.changed());
            verify(lockStatement, times(1)).executeQuery();
            verify(updateStatement, times(1)).executeUpdate();

            // Pre-booking correction: single FOR UPDATE lock, updates singleton.
            when(lockRows.getString("time_zone")).thenReturn("Africa/Tunis");
            var corrected = repository.setTimeZone("Europe/Paris");
            assertEquals("Africa/Tunis", corrected.previous());
            assertEquals("Europe/Paris", corrected.selected());
            assertTrue(corrected.changed());
            verify(lockStatement, times(2)).executeQuery();
            verify(updateStatement, times(2)).executeUpdate();

            // Same timezone: single FOR UPDATE lock, skips appointments check and UPDATE.
            when(lockRows.getString("time_zone")).thenReturn("Europe/Paris");
            var noOp = repository.setTimeZone("Europe/Paris");
            assertEquals("Europe/Paris", noOp.previous());
            assertEquals("Europe/Paris", noOp.selected());
            assertFalse(noOp.changed());
            verify(lockStatement, times(3)).executeQuery();
            verify(checkStatement, times(2)).executeQuery();
            verify(updateStatement, times(2)).executeUpdate();

            // Existing appointment prevents timezone change.
            when(checkRows.getBoolean(1)).thenReturn(true);
            assertThrows(AppointmentTimeZoneLocked.class, () -> repository.setTimeZone("UTC"));
            verify(lockStatement, times(4)).executeQuery();
            verify(updateStatement, times(2)).executeUpdate();
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void setTimeZoneEnforcesOwnerOnlyAndRejectsRevocationAfterAcquiringLock() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var lockStatement = mock(PreparedStatement.class);
        var lockRows = mock(ResultSet.class);
        var checkStatement = mock(PreparedStatement.class);
        var updateStatement = mock(PreparedStatement.class);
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

        UUID cabinet = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var account = mock(CurrentAccount.class);
        var authorization = mock(CabinetAuthorizationService.class);
        when(account.requireId()).thenReturn(actor);
        when(authorization.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);

        var repository = repository(factory, account, authorization);
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            // Non-owner with READ_WRITE permission is rejected before acquiring the row lock.
            when(authorization.isOwner(cabinet, actor)).thenReturn(false);
            when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(true);
            assertThrows(AccessDeniedException.class, () -> repository.setTimeZone("UTC"));
            verify(lockStatement, never()).executeQuery();

            // Ownership revoked while waiting for the row lock is rejected before mutation.
            when(authorization.isOwner(cabinet, actor)).thenReturn(true, false);
            assertThrows(AccessDeniedException.class, () -> repository.setTimeZone("UTC"));
            verify(lockStatement, times(1)).executeQuery();
            verify(checkStatement, never()).executeQuery();
            verify(updateStatement, never()).executeUpdate();

            // Write permission revoked while waiting for the row lock is rejected before mutation.
            when(authorization.isOwner(cabinet, actor)).thenReturn(true);
            when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(true, false);
            assertThrows(AccessDeniedException.class, () -> repository.setTimeZone("UTC"));
            verify(lockStatement, times(2)).executeQuery();
            verify(checkStatement, never()).executeQuery();
            verify(updateStatement, never()).executeUpdate();
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void recordsStageAndSqlTemplateOnSetTimeZoneJdbcFailure() throws SQLException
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
        when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(true);

        var repository = repository(factory, account, authorization);
        String requestId = UUID.randomUUID().toString();
        String previousMdc = MDC.get("requestId");
        MDC.put("requestId", requestId);
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            var unavailable = assertThrows(AppointmentUnavailable.class, () -> repository.setTimeZone("UTC"));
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

    private static AgendaSettingsRepository repository(EntityManagerFactory factory, CurrentAccount account,
        CabinetAuthorizationService authorization)
    {
        return new AgendaSettingsRepository(new AppointmentPersistence(factory), account, authorization);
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

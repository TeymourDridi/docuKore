package com.docukore.tenant;

import com.docukore.audit.AuditEvent;
import com.docukore.audit.AuditEventRepository;
import com.docukore.support.AuditFailureLogCapture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.hibernate.jdbc.Work;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.slf4j.MDC;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Inject only JDBC edge failures; real PostgreSQL coverage proves transaction and tenant behavior separately. */
class AuditEventRepositoryTest
{
    /** Transaction-bound factory used by the production lookup. */
    private final EntityManagerFactory factory = mock(EntityManagerFactory.class);
    /** Joined tenant persistence context. */
    private final EntityManager manager = mock(EntityManager.class);
    /** Existing Hibernate session, not a replacement connection source. */
    private final Session session = mock(Session.class);
    /** Enlisted JDBC connection, which must never be closed by the repository. */
    private final Connection connection = mock(Connection.class);
    /** Statement lifecycle owned by the repository. */
    private final PreparedStatement statement = mock(PreparedStatement.class);
    /** Independently generated fictional cabinet identity. */
    private final UUID cabinet = UUID.randomUUID();
    /** Thread-confined trusted scope. */
    private TenantContext.Scope scope;
    /** Subject under test. */
    private final AuditEventRepository repository = new AuditEventRepository(factory);

    @BeforeEach
    void bindEnlistedSession() throws Exception
    {
        scope = TenantContext.open(cabinet, "synthetic_audit");
        TransactionSynchronizationManager.bindResource(factory, new EntityManagerHolder(manager));
        when(manager.isJoinedToTransaction()).thenReturn(true);
        when(manager.unwrap(Session.class)).thenReturn(session);
        when(session.getTenantIdentifierValue()).thenReturn(cabinet);
        when(session.getTransaction()).thenReturn(mock(org.hibernate.Transaction.class));
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);
        doAnswer(invocation ->
        {
            invocation.<Work>getArgument(0).execute(connection);
            return null;
        }).when(session).doWork(any(Work.class));
    }

    @AfterEach
    void releaseThreadState()
    {
        TransactionSynchronizationManager.unbindResourceIfPossible(factory);
        scope.close();
    }

    @Test
    void refusesAnUnjoinedTransactionBeforeExecutingSql()
    {
        when(manager.isJoinedToTransaction()).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> repository.save(event()));
        verify(session, never()).doWork(any(Work.class));
    }

    @Test
    void refusesMissingTrustedContextBeforeExecutingSql()
    {
        scope.close();
        assertThrows(IllegalStateException.class, () -> repository.save(event()));
        verify(session, never()).doWork(any(Work.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"22P02", "23505", "23514", "08006", "40001", "XX000"})
    void retainsOriginalDriverStateVendorMessageAndChainedExceptions(String state) throws Exception
    {
        SQLException driver = new SQLException("fictional driver detail", state, 17);
        SQLException next = new SQLException("fictional chained detail", "01000", 29);
        driver.setNextException(next);
        when(statement.executeUpdate()).thenThrow(driver);
        var event = event();
        event.setChangedFields("[\"status\"]");
        try (var logs = AuditFailureLogCapture.open())
        {
            DataAccessException failure = assertThrows(DataAccessException.class, () -> repository.save(event));
            assertSame(driver, failure.getCause());
            assertSame(next, driver.getNextException());
            var error = logs.event(null, "AUDIT_INSERT_FAILED", "sqlState=" + state, "vendorCode=17",
                "fictional driver detail", "entityId=" + event.entityId(), "changedFields=[\"status\"]");
            assertNotNull(error.getThrowableProxy());
            logs.event(null, "AUDIT_JDBC_NEXT_EXCEPTION", "sqlState=01000", "vendorCode=29",
                "fictional chained detail");
        }
        verify(statement).close();
        verify(connection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void rejectsNonOneInsertCountWithoutClaimingSuccess(int count) throws Exception
    {
        when(statement.executeUpdate()).thenReturn(count);
        try (var logs = AuditFailureLogCapture.open())
        {
            DataAccessException failure = assertThrows(DataAccessException.class, () -> repository.save(event()));
            assertTrue(failure.getMessage().contains("actual=" + count));
            var rejected = logs.event(null, "AUDIT_INSERT_FAILED", "stage=ROW_COUNT", "actual=" + count);
            assertNotNull(rejected.getThrowableProxy());
        }
        verify(connection, never()).commit();
        verify(connection, never()).close();
    }

    @Test
    void unexpectedNonSqlFailureIsNotSwallowedOrReclassified() throws Exception
    {
        var failure = new IllegalStateException("Synthetic non-SQL failure");
        when(statement.executeUpdate()).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> repository.save(event())));
        verify(connection, never()).close();
    }

    @Test
    void nonSqlPrimaryRetainsSuppressedStatementCloseFailure() throws Exception
    {
        var primary = new IllegalStateException("Synthetic non-SQL failure");
        var close = new SQLException("fictional close detail", "08006");
        when(statement.executeUpdate()).thenThrow(primary);
        org.mockito.Mockito.doThrow(close).when(statement).close();
        assertSame(primary, assertThrows(IllegalStateException.class, () -> repository.save(event())));
        assertEquals(1, primary.getSuppressed().length);
        assertSame(close, primary.getSuppressed()[0]);
        verify(statement).close();
        verify(connection, never()).close();
    }

    @Test
    void preparationFailureIsReportedEvenWithoutSqlState() throws Exception
    {
        SQLException original = new SQLException("fictional prepare detail");
        when(connection.prepareStatement(anyString())).thenThrow(original);
        try (var logs = AuditFailureLogCapture.open())
        {
            DataAccessException failure = assertThrows(DataAccessException.class, () -> repository.save(event()));
            assertSame(original, failure.getCause());
            logs.event(null, "AUDIT_INSERT_FAILED", "sqlState=null", "stage=PREPARE", original.getMessage());
        }
        verify(connection, never()).close();
    }

    @Test
    void statementCloseFailureRetainsItsOriginalCauseAndStage() throws Exception
    {
        var original = new SQLException("fictional close detail", "08006");
        org.mockito.Mockito.doThrow(original).when(statement).close();
        try (var logs = AuditFailureLogCapture.open())
        {
            DataAccessException failure = assertThrows(DataAccessException.class, () -> repository.save(event()));
            assertSame(original, failure.getCause());
            logs.event(null, "AUDIT_INSERT_FAILED", "sqlState=08006", "stage=CLOSE", original.getMessage());
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "bbbbbbbb-cccc-dddd-eeee-ffffffffffff")
    void successAndFailureDoNotChangeExistingOrAbsentMdc(String requestId) throws Exception
    {
        var previous = MDC.getCopyOfContextMap();
        try
        {
            if (requestId == null)
            {
                MDC.remove("requestId");
            } else
            {
                MDC.put("requestId", requestId);
            }
            MDC.put("syntheticUnrelatedKey", "syntheticUnrelatedValue");
            repository.save(event());
            assertEquals(requestId, MDC.get("requestId"));
            assertEquals("syntheticUnrelatedValue", MDC.get("syntheticUnrelatedKey"));
            when(statement.executeUpdate()).thenThrow(new SQLException("synthetic-mdc-detail", "23514"));
            try (var logs = AuditFailureLogCapture.open())
            {
                assertThrows(DataAccessException.class, () -> repository.save(event()));
                logs.event(requestId, "AUDIT_INSERT_FAILED", "sqlState=23514", "synthetic-mdc-detail");
            }
            assertEquals(requestId, MDC.get("requestId"));
            assertEquals("syntheticUnrelatedValue", MDC.get("syntheticUnrelatedKey"));
        } finally
        {
            if (previous == null)
            {
                MDC.remove("requestId");
                MDC.remove("syntheticUnrelatedKey");
            } else
            {
                MDC.setContextMap(previous);
            }
        }
    }

    @Test
    void bindsEveryColumnAndDoesNotFlushUnrelatedEntities() throws Exception
    {
        AuditEvent event = event();
        event.setIpAddress("2001:db8::1");
        event.setUserAgent("Synthetic mapping client");
        event.setChangedFields("[\"status\"]");
        event.setPreviousValues("{\"flag\":false}");
        event.setNewValues("{\"flag\":true}");
        event.setMetadata("{\"outcome\":\"SUCCESS\"}");
        assertSame(event, repository.save(event));
        Object[] values = {event.id(), cabinet, event.entityType(), event.entityId(), event.operation(),
                          event.userId(), event.userRole(), event.timestamp(), event.ipAddress(), event.userAgent(),
                          event.changedFields(), event.previousValues(), event.newValues(), event.metadata()};
        for (int index = 0; index < values.length; index++)
        {
            verify(statement).setObject(index + 1, values[index]);
        }
        verify(manager, never()).flush();
        verify(manager, never()).persist(any());
        verify(connection, never()).close();
        verify(connection, never()).commit();
    }

    /** @return a fictional audit event bound to the active tenant */
    private AuditEvent event()
    {
        return new AuditEvent(UUID.randomUUID(), cabinet, "document", UUID.randomUUID(), "CREATE",
            UUID.randomUUID(), "OWNER", OffsetDateTime.parse("2026-03-04T10:11:12Z"));
    }
}

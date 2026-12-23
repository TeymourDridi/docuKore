package com.docukore.cabinet.appointment;

import ch.qos.logback.classic.Level;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for AppointmentEventRepository JDBC binding, named-column mapping, array cleanup and diagnostics. */
class AppointmentEventRepositoryTest
{
    /** Fictional tenant schema for isolated event persistence boundary assertions. */
    private static final String SCHEMA = "tenant_fictional_events";

    @Test
    void rejectsInvalidPaginationAndMissingTenantOrJoinedSession()
    {
        var factory = mock(EntityManagerFactory.class);
        var repository = repository(factory);
        UUID appointmentId = UUID.randomUUID();

        assertThrows(IllegalArgumentException.class, () -> repository.history(appointmentId, -1, 20));
        assertThrows(IllegalArgumentException.class, () -> repository.history(appointmentId, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> repository.history(appointmentId, 0, 101));
        verify(factory, never()).createEntityManager();

        Instant at = Instant.parse("2026-12-10T09:00:00Z");
        var event = new AppointmentEvent(UUID.randomUUID(), appointmentId, 1L, "CREATED", UUID.randomUUID(),
            "OWNER", at, null, null, null, at, at.plusSeconds(1800), AppointmentStatus.SCHEDULED, List.of("status"));

        assertThrows(IllegalStateException.class, () -> repository.insertEvent(event));
        assertThrows(IllegalStateException.class, () -> repository.history(appointmentId, 0, 20));
        assertThrows(IllegalStateException.class, () -> repository.countHistory(appointmentId));

        UUID cabinet = UUID.randomUUID();
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            assertThrows(IllegalStateException.class, () -> repository.insertEvent(event));
            assertThrows(IllegalStateException.class, () -> repository.history(appointmentId, 0, 20));
            assertThrows(IllegalStateException.class, () -> repository.countHistory(appointmentId));
        }
    }

    @Test
    void insertsCreationAndTransitionEventsPreservingFieldOrderEmptyArrayAndArrayCleanup() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var insertStatement = mock(PreparedStatement.class);
        var createdArray = mock(Array.class);
        var emptyArray = mock(Array.class);
        var zeroRowsArray = mock(Array.class);
        var failedArray = mock(Array.class);
        when(connection.prepareStatement(anyString())).thenReturn(insertStatement);
        when(connection.createArrayOf(eq("text"), any()))
            .thenReturn(createdArray, emptyArray, zeroRowsArray, failedArray);
        var sqlFailure = new SQLException("fictional event insert failure", "23514", 4);
        when(insertStatement.executeUpdate()).thenReturn(1, 1, 0).thenThrow(sqlFailure);

        UUID cabinet = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        Instant occurredAt = Instant.parse("2026-12-01T08:00:00Z");
        Instant firstStart = Instant.parse("2026-12-10T09:00:00Z");
        Instant firstEnd = Instant.parse("2026-12-10T09:30:00Z");
        Instant movedStart = Instant.parse("2026-12-10T11:00:00Z");
        Instant movedEnd = Instant.parse("2026-12-10T11:45:00Z");
        var created = new AppointmentEvent(UUID.randomUUID(), appointmentId, 1L, "CREATED", actorId, "OWNER",
            occurredAt, null, null, null, firstStart, firstEnd, AppointmentStatus.SCHEDULED,
            List.of("notes", "duration_minutes", "ends_at", "starts_at"));
        var transition = new AppointmentEvent(UUID.randomUUID(), appointmentId, 2L, "STATUS_CHANGED", actorId,
            "MEMBER", occurredAt.plusSeconds(60), firstStart, firstEnd, AppointmentStatus.SCHEDULED, movedStart,
            movedEnd, AppointmentStatus.CANCELLED, List.of());

        var repository = repository(factory);
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            repository.insertEvent(created);
            var arrayCaptor = org.mockito.ArgumentCaptor.forClass(Object[].class);
            verify(connection).createArrayOf(eq("text"), arrayCaptor.capture());
            assertArrayEquals(new String[] {"notes", "duration_minutes", "ends_at", "starts_at"},
                arrayCaptor.getValue());
            verify(insertStatement).setObject(1, created.id());
            verify(insertStatement).setObject(2, appointmentId);
            verify(insertStatement).setLong(3, 1L);
            verify(insertStatement).setString(4, "CREATED");
            verify(insertStatement).setObject(5, actorId);
            verify(insertStatement).setString(6, "OWNER");
            verify(insertStatement).setObject(7, OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC));
            verify(insertStatement).setNull(8, Types.TIMESTAMP_WITH_TIMEZONE);
            verify(insertStatement).setNull(9, Types.TIMESTAMP_WITH_TIMEZONE);
            verify(insertStatement).setString(10, null);
            verify(insertStatement).setObject(11, OffsetDateTime.ofInstant(firstStart, ZoneOffset.UTC));
            verify(insertStatement).setObject(12, OffsetDateTime.ofInstant(firstEnd, ZoneOffset.UTC));
            verify(insertStatement).setString(13, "SCHEDULED");
            verify(insertStatement).setArray(14, createdArray);
            verify(insertStatement).setObject(15, appointmentId);
            verify(insertStatement).setObject(16, cabinet);
            verify(createdArray).free();

            repository.insertEvent(transition);
            verify(insertStatement).setObject(8, OffsetDateTime.ofInstant(firstStart, ZoneOffset.UTC));
            verify(insertStatement).setObject(9, OffsetDateTime.ofInstant(firstEnd, ZoneOffset.UTC));
            verify(insertStatement).setString(10, "SCHEDULED");
            verify(insertStatement).setArray(14, emptyArray);
            verify(emptyArray).free();

            assertThrows(AppointmentUnavailable.class, () -> repository.insertEvent(transition));
            verify(zeroRowsArray).free();

            var unavailable = assertThrows(AppointmentUnavailable.class, () -> repository.insertEvent(transition));
            assertSame(sqlFailure, unavailable.getCause());
            verify(failedArray).free();
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void mapsNamedEventColumnsPreservesChangedFieldsOrderHandlesNullOrEmptyArraysAndFreesJdbcArrays()
        throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_REPEATABLE_READ);
        var historyStatement = mock(PreparedStatement.class);
        var historyRows = mock(ResultSet.class);
        var countStatement = mock(PreparedStatement.class);
        var countRows = mock(ResultSet.class);
        var orderedArray = mock(Array.class);
        var emptyArray = mock(Array.class);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation ->
        {
            String sql = invocation.getArgument(0, String.class);
            return sql.startsWith("SELECT count(*) AS total") ? countStatement : historyStatement;
        });

        UUID cabinet = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        UUID thirdId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID memberId = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-12-01T08:00:00Z");
        Instant t2 = Instant.parse("2026-12-02T09:15:00Z");
        Instant t3 = Instant.parse("2026-12-03T10:30:00Z");
        Instant start1 = Instant.parse("2026-12-10T09:00:00Z");
        Instant end1 = Instant.parse("2026-12-10T09:30:00Z");
        Instant start2 = Instant.parse("2026-12-10T14:00:00Z");
        Instant end2 = Instant.parse("2026-12-10T14:45:00Z");

        when(historyStatement.executeQuery()).thenReturn(historyRows);
        when(historyRows.next()).thenReturn(true, true, true, false);
        when(historyRows.getObject("event_id", UUID.class)).thenReturn(thirdId, secondId, firstId);
        when(historyRows.getObject("appointment_id", UUID.class)).thenReturn(appointmentId);
        when(historyRows.getLong("version")).thenReturn(3L, 2L, 1L);
        when(historyRows.getString("event_kind")).thenReturn("STATUS_CHANGED", "RESCHEDULED", "CREATED");
        when(historyRows.getObject("actor_id", UUID.class)).thenReturn(ownerId, memberId, ownerId);
        when(historyRows.getString("actor_role")).thenReturn("OWNER", "MEMBER", "OWNER");
        when(historyRows.getObject("occurred_at", OffsetDateTime.class)).thenReturn(
            OffsetDateTime.ofInstant(t3, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(t2, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(t1, ZoneOffset.UTC));
        when(historyRows.getObject("previous_starts_at", OffsetDateTime.class)).thenReturn(
            OffsetDateTime.ofInstant(start2, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(start1, ZoneOffset.UTC),
            null);
        when(historyRows.getObject("previous_ends_at", OffsetDateTime.class)).thenReturn(
            OffsetDateTime.ofInstant(end2, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(end1, ZoneOffset.UTC),
            null);
        when(historyRows.getString("previous_status")).thenReturn("SCHEDULED", "SCHEDULED", null);
        when(historyRows.getObject("new_starts_at", OffsetDateTime.class)).thenReturn(
            OffsetDateTime.ofInstant(start2, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(start2, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(start1, ZoneOffset.UTC));
        when(historyRows.getObject("new_ends_at", OffsetDateTime.class)).thenReturn(
            OffsetDateTime.ofInstant(end2, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(end2, ZoneOffset.UTC),
            OffsetDateTime.ofInstant(end1, ZoneOffset.UTC));
        when(historyRows.getString("new_status")).thenReturn("CANCELLED", "SCHEDULED", "SCHEDULED");
        when(historyRows.getArray("changed_fields")).thenReturn(emptyArray, orderedArray, null);
        when(emptyArray.getArray()).thenReturn(new Object[0]);
        when(orderedArray.getArray()).thenReturn(new Object[] {"notes", "duration_minutes", "ends_at", "starts_at"});

        when(countStatement.executeQuery()).thenReturn(countRows);
        when(countRows.next()).thenReturn(true, true);
        when(countRows.getLong("total")).thenReturn(3L, 0L);

        var repository = repository(factory);
        try (var tenant = mockStatic(TenantContext.class))
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            assertEquals(3L, repository.countHistory(appointmentId));
            assertEquals(0L, repository.countHistory(UUID.randomUUID()));

            var events = repository.history(appointmentId, 2, 10);
            verify(historyStatement).setObject(1, cabinet);
            verify(historyStatement).setObject(2, appointmentId);
            verify(historyStatement).setInt(3, 10);
            verify(historyStatement).setLong(4, 20L);
            assertEquals(List.of(
                new AppointmentEvent(thirdId, appointmentId, 3L, "STATUS_CHANGED", ownerId, "OWNER", t3,
                    start2, end2, AppointmentStatus.SCHEDULED, start2, end2, AppointmentStatus.CANCELLED, List.of()),
                new AppointmentEvent(secondId, appointmentId, 2L, "RESCHEDULED", memberId, "MEMBER", t2,
                    start1, end1, AppointmentStatus.SCHEDULED, start2, end2, AppointmentStatus.SCHEDULED,
                    List.of("notes", "duration_minutes", "ends_at", "starts_at")),
                new AppointmentEvent(firstId, appointmentId, 1L, "CREATED", ownerId, "OWNER", t1,
                    null, null, null, start1, end1, AppointmentStatus.SCHEDULED, List.of())),
                events);
            verify(emptyArray).free();
            verify(orderedArray).free();
        } finally
        {
            TransactionSynchronizationManager.unbindResource(factory);
        }
    }

    @Test
    void recordsDiagnosticStageAndSqlTemplateWithoutLeakingEventValuesOnJdbcFailures() throws SQLException
    {
        var factory = mock(EntityManagerFactory.class);
        var connection = bindJoinedSession(factory, Connection.TRANSACTION_READ_COMMITTED);
        var insertStatement = mock(PreparedStatement.class);
        var readStatement = mock(PreparedStatement.class);
        var countStatement = mock(PreparedStatement.class);
        var array = mock(Array.class);
        when(connection.createArrayOf(eq("text"), any())).thenReturn(array);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation ->
        {
            String sql = invocation.getArgument(0, String.class);
            if (sql.startsWith("INSERT INTO"))
            {
                return insertStatement;
            }
            if (sql.startsWith("SELECT count(*) AS total"))
            {
                return countStatement;
            }
            return readStatement;
        });

        var insertFailure = new SQLException("event insert timeout", "57014", 21);
        var readFailure = new SQLException("event read timeout", "57014", 22);
        var countFailure = new SQLException("event count timeout", "57014", 23);
        when(insertStatement.executeUpdate()).thenThrow(insertFailure);
        when(readStatement.executeQuery()).thenThrow(readFailure);
        when(countStatement.executeQuery()).thenThrow(countFailure);

        UUID cabinet = UUID.randomUUID();
        UUID appointmentId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        Instant at = Instant.parse("2026-12-10T09:00:00Z");
        String sensitiveMarker = "fictional-unlogged-event-marker";
        var event = new AppointmentEvent(UUID.randomUUID(), appointmentId, 1L, sensitiveMarker, actorId, "OWNER",
            at, null, null, null, at, at.plusSeconds(1800), AppointmentStatus.SCHEDULED, List.of(sensitiveMarker));

        String r1 = UUID.randomUUID().toString();
        String r2 = UUID.randomUUID().toString();
        String r3 = UUID.randomUUID().toString();
        String previousMdc = MDC.get("requestId");
        var repository = repository(factory);
        try (var tenant = mockStatic(TenantContext.class); var logs = AuditFailureLogCapture.open())
        {
            tenant.when(TenantContext::requireCabinetId).thenReturn(cabinet);
            tenant.when(TenantContext::getSchemaName).thenReturn(SCHEMA);

            MDC.put("requestId", r1);
            assertSame(insertFailure,
                assertThrows(AppointmentUnavailable.class, () -> repository.insertEvent(event)).getCause());
            var insertDiagnostic = logs.event(r1, "APPOINTMENT_JDBC_FAILED",
                "stage=HISTORY_INSERT",
                "cabinetId=" + cabinet,
                "schema=" + SCHEMA,
                "sqlState=57014",
                "vendorCode=21",
                "INSERT INTO \"" + SCHEMA + "\".appointment_events");
            assertEquals(Level.ERROR, insertDiagnostic.getLevel());
            assertNotNull(insertDiagnostic.getThrowableProxy());
            assertFalse(insertDiagnostic.getFormattedMessage().contains(sensitiveMarker));
            assertFalse(insertDiagnostic.getFormattedMessage().contains(appointmentId.toString()));

            MDC.put("requestId", r2);
            assertSame(readFailure, assertThrows(AppointmentUnavailable.class,
                () -> repository.history(appointmentId, 0, 20)).getCause());
            var readDiagnostic = logs.event(r2, "APPOINTMENT_JDBC_FAILED",
                "stage=HISTORY_READ",
                "sqlState=57014",
                "vendorCode=22",
                "FROM \"" + SCHEMA + "\".appointment_events e",
                "ORDER BY e.version DESC");
            assertFalse(readDiagnostic.getFormattedMessage().contains(appointmentId.toString()));

            MDC.put("requestId", r3);
            assertSame(countFailure, assertThrows(AppointmentUnavailable.class,
                () -> repository.countHistory(appointmentId)).getCause());
            var countDiagnostic = logs.event(r3, "APPOINTMENT_JDBC_FAILED",
                "stage=HISTORY_COUNT",
                "sqlState=57014",
                "vendorCode=23",
                "SELECT count(*) AS total",
                "FROM \"" + SCHEMA + "\".appointment_events e");
            assertFalse(countDiagnostic.getFormattedMessage().contains(appointmentId.toString()));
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

    private static AppointmentEventRepository repository(EntityManagerFactory factory)
    {
        return new AppointmentEventRepository(new AppointmentPersistence(factory));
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

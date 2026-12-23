package com.docukore.cabinet.appointment;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.access.Permission;
import com.docukore.identity.CurrentAccount;
import com.docukore.support.AuditFailureLogCapture;
import com.docukore.cabinet.access.AuthorizedCabinetAccessWithPermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Deterministic lifecycle policy tests; real transaction/constraint behavior is covered separately. */
class AppointmentServiceTest
{
    /** Trusted fixture actor. */
    private final UUID actor = UUID.randomUUID();
    /** Trusted fixture cabinet. */
    private final UUID cabinet = UUID.randomUUID();
    /** Existing immutable patient association. */
    private final UUID patient = UUID.randomUUID();
    /** Fixed instant for exact no-show boundary assertions. */
    private final Instant now = Instant.parse("2026-12-01T10:00:00Z");
    /** Agenda readiness and singleton timezone configuration seam. */
    private AgendaSettingsRepository settings;
    /** Existing joined-transaction repository seam. */
    private AppointmentRepository repository;
    /** Append-only lifecycle event repository seam. */
    private AppointmentEventRepository eventRepository;
    /** Real policy service with isolated external boundaries. */
    private AppointmentService service;
    /** Metadata-only audit boundary. */
    private AuditService audit;
    /** Fresh permission resolver. */
    private CabinetAuthorizationService authorization;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepare()
    {
        settings = mock(AgendaSettingsRepository.class);
        repository = mock(AppointmentRepository.class);
        eventRepository = mock(AppointmentEventRepository.class);
        CurrentAccount account = mock(CurrentAccount.class);
        authorization = mock(CabinetAuthorizationService.class);
        var access = mock(AuthorizedCabinetAccessWithPermissions.class);
        audit = mock(AuditService.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var writes = new TransactionTemplate(manager);
        writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var reads = new TransactionTemplate(manager);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        when(account.requireId()).thenReturn(actor);
        when(authorization.requireSoleAvailableCabinet(actor)).thenReturn(cabinet);
        when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(true);
        when(authorization.isOwner(cabinet, actor)).thenReturn(true);
        when(access.executeRead(eq(cabinet), any(Supplier.class)))
            .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get());
        when(access.executeWrite(eq(cabinet), any(Supplier.class)))
            .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get());
        when(settings.timeZone()).thenReturn("UTC");
        when(settings.lockConfiguredTimeZone()).thenReturn("UTC");
        service = new AppointmentService(settings, repository, eventRepository, account, authorization, access, audit,
            writes, reads, Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void unsetContextDoesNotInventZoneOrToday()
    {
        when(settings.timeZone()).thenReturn(null);
        var response = service.context();
        assertNull(response.timeZone());
        assertNull(response.today());
        assertTrue(response.canWrite());
        assertTrue(response.canInitializeTimeZone());
        verify(audit).recordEvent(cabinet, "cabinet", cabinet, "VIEW", null);
    }

    @Test
    void contextUsesCabinetLocalTodayAndCurrentAuthority()
    {
        when(settings.timeZone()).thenReturn("Pacific/Kiritimati");
        when(authorization.isOwner(cabinet, actor)).thenReturn(false);
        when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(false);
        var response = service.context();
        assertEquals(LocalDate.parse("2026-12-02"), response.today());
        assertFalse(response.canWrite());
        assertFalse(response.canInitializeTimeZone());
    }

    @Test
    void dayRequiresSetupAndValidPagination()
    {
        when(settings.timeZone()).thenReturn(null);
        assertThrows(AppointmentSetupRequired.class, () -> service.day(null, 0, 50));
        assertThrows(AppointmentService.InvalidInput.class, () -> service.day(null, -1, 50));
        assertThrows(AppointmentService.InvalidInput.class, () -> service.day(null, 0, 101));
    }

    @Test
    void skippedCivilDayHasZeroTotalsAndCabinetBoundaries()
    {
        when(settings.timeZone()).thenReturn("Pacific/Apia");
        when(repository.findDay(any(), eq(0), eq(50))).thenReturn(List.of());
        var response = service.day("2011-12-30", 0, 50);
        assertEquals(0, response.totalElements());
        assertEquals(0, response.totalPages());
        assertEquals(response.dayStart(), response.dayEnd());
        assertTrue(response.content().isEmpty());
    }

    @Test
    void dayAuditUsesActualCabinetAndDefaultDateUsesCabinetClock()
    {
        when(settings.timeZone()).thenReturn("Pacific/Kiritimati");
        when(repository.findDay(any(), eq(0), eq(50))).thenReturn(List.of());
        var response = service.day(null, 0, 50);
        assertEquals(LocalDate.parse("2026-12-02"), response.date());
        assertEquals(Instant.parse("2026-12-01T10:00:00Z"), response.dayStart());
        assertEquals(Instant.parse("2026-12-02T10:00:00Z"), response.dayEnd());
        verify(audit).recordEvent(cabinet, "cabinet", cabinet, "VIEW", null);
    }

    @Test
    void sameTimezoneIsNoOpChangedTimezoneAuditsOnceAndMemberCannotInitialize()
    {
        when(settings.setTimeZone("UTC"))
            .thenReturn(new AgendaSettingsRepository.TimeZoneChange("UTC", "UTC"));
        service.setTimeZone(new AgendaTimeZoneRequest("UTC"));
        verify(settings, never()).lockTimeZone();
        verify(audit, never()).recordEvent(any(), anyString(), any(), eq("UPDATE"), any());

        when(settings.setTimeZone("Europe/Paris"))
            .thenReturn(new AgendaSettingsRepository.TimeZoneChange("UTC", "Europe/Paris"));
        var updated = service.setTimeZone(new AgendaTimeZoneRequest("Europe/Paris"));
        assertEquals("Europe/Paris", updated.timeZone());
        verify(audit).recordEvent(cabinet, "cabinet", cabinet, "UPDATE", null);

        doThrow(new AccessDeniedException("Agenda timezone setup is denied"))
            .when(settings).setTimeZone("Africa/Tunis");
        assertThrows(AccessDeniedException.class,
            () -> service.setTimeZone(new AgendaTimeZoneRequest("Africa/Tunis")));

        doThrow(new IllegalStateException("synthetic timezone audit failure"))
            .when(audit).recordEvent(eq(cabinet), eq("cabinet"), eq(cabinet), eq("UPDATE"), isNull());
        assertThrows(IllegalStateException.class,
            () -> service.setTimeZone(new AgendaTimeZoneRequest("Europe/Paris")));
    }

    @Test
    void createIsScheduledWithTrustedActorAndOneVersionOneEventAndValueFreeAudit()
    {
        when(repository.find(any())).thenAnswer(invocation -> row(invocation.getArgument(0),
            AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 1));
        var response = service.create(new CreateAppointmentRequest(patient, "2026-12-01T09:00", null,
            30, " Fictional reason ", " Fictional notes "));
        assertEquals(AppointmentStatus.SCHEDULED, response.status());
        assertEquals(1, response.version());
        var rows = org.mockito.ArgumentCaptor.forClass(AppointmentRow.class);
        verify(repository).insert(rows.capture());
        assertEquals(actor, rows.getValue().createdBy());
        assertEquals(actor, rows.getValue().updatedBy());
        assertEquals(patient, rows.getValue().patientId());
        assertEquals("Fictional reason", rows.getValue().reason());
        var events = org.mockito.ArgumentCaptor.forClass(AppointmentEvent.class);
        verify(eventRepository).insertEvent(events.capture());
        assertEquals("CREATED", events.getValue().eventKind());
        assertEquals(1, events.getValue().version());
        assertEquals(actor, events.getValue().actorId());
        assertEquals("OWNER", events.getValue().actorRole());
        assertNull(events.getValue().previousStatus());
        verify(audit).recordEvent(cabinet, "appointment", response.id(), "CREATE", null);
    }

    @Test
    void creationRejectsArchivedPatientAndFreshPermissionRevocationBeforeWrite()
    {
        when(repository.lockPatient(patient)).thenReturn(true);
        assertThrows(AppointmentService.PatientUnavailable.class, () -> service.create(create()));
        verify(repository, never()).insert(any());
        when(repository.lockPatient(patient)).thenReturn(false);
        when(authorization.hasPermission(cabinet, actor, Permission.READ_WRITE)).thenReturn(false);
        assertThrows(AccessDeniedException.class, () -> service.create(create()));
        verify(repository, never()).insert(any());
    }

    @Test
    void staleEvenIdenticalPatchFailsBeforeNoOp()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 2);
        assertThrows(AppointmentService.Stale.class,
            () -> service.update(original.id(), patch(1L, Map.of())));
        verify(repository, never()).update(any(), anyLong());
        verify(eventRepository, never()).insertEvent(any());
    }

    @Test
    void staleSameStateStatusStillFailsWithoutAnEventOrAudit()
    {
        var original = existing(AppointmentStatus.CANCELLED, now.minusSeconds(3600), 2);
        assertThrows(AppointmentService.Stale.class,
            () -> service.status(original.id(), new UpdateAppointmentStatusRequest(1L,
                AppointmentStatus.CANCELLED, null)));
        verify(repository, never()).update(any(), anyLong());
        verify(eventRepository, never()).insertEvent(any());
        verify(audit, never()).recordEvent(any(), anyString(), any(), anyString(), any());
    }

    @Test
    void omittedFieldsAndSameValuesAreNoOpButExplicitNullClearsText()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 1);
        var unchanged = service.update(original.id(), patch(1L, Map.of("reason", " Fictional reason ")));
        assertEquals(1, unchanged.version());
        assertEquals(original.createdAt(), unchanged.createdAt());
        assertEquals(original.updatedAt(), unchanged.updatedAt());
        verify(repository, never()).update(any(), anyLong());
        verify(eventRepository, never()).insertEvent(any());
        verify(audit, never()).recordEvent(any(), anyString(), any(), anyString(), any());
        Map<String, Object> clear = new HashMap<>();
        clear.put("reason", null);
        var changed = service.update(original.id(), patch(1L, clear));
        assertEquals(2, changed.version());
        assertNull(changed.reason());
        assertEquals("Fictional notes", changed.notes());
        var capture = org.mockito.ArgumentCaptor.forClass(AppointmentRow.class);
        verify(repository).update(capture.capture(), eq(1L));
        assertEquals(original.id(), capture.getValue().id());
        assertEquals(patient, capture.getValue().patientId());
        assertEquals(original.createdAt(), capture.getValue().createdAt());
    }

    @Test
    void omittedSchedulePreservesExactStoredInstants()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(1), 1);
        var changed = service.update(original.id(), patch(1L, Map.of("notes", "changed")));
        assertEquals(original.startsAt(), changed.startsAt());
        assertEquals(original.endsAt(), changed.endsAt());
    }

    @Test
    void rescheduleRetainsIdAndRecordsPreviousAndNewTimes()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 1);
        var changed = service.update(original.id(), patch(1L, Map.of("localStart", "2026-12-01T11:00")));
        assertEquals(original.id(), changed.id());
        assertEquals(Instant.parse("2026-12-01T11:00:00Z"), changed.startsAt());
        assertEquals(2, changed.version());
        var capture = org.mockito.ArgumentCaptor.forClass(AppointmentEvent.class);
        verify(eventRepository).insertEvent(capture.capture());
        assertEquals("RESCHEDULED", capture.getValue().eventKind());
        assertEquals(original.startsAt(), capture.getValue().previousStartsAt());
        assertEquals(changed.startsAt(), capture.getValue().newStartsAt());
    }

    @ParameterizedTest
    @EnumSource(AppointmentStatus.class)
    void onlyScheduledCanBeEdited(AppointmentStatus status)
    {
        var original = existing(status, now.minusSeconds(3600), 1);
        if (status == AppointmentStatus.SCHEDULED)
        {
            assertEquals(2, service.update(original.id(), patch(1L, Map.of("notes", "changed"))).version());
        } else
        {
            assertThrows(AppointmentService.TransitionInvalid.class,
                () -> service.update(original.id(), patch(1L, Map.of("notes", "changed"))));
        }
    }

    @ParameterizedTest
    @EnumSource(AppointmentStatus.class)
    void completeTransitionMatrixAndCurrentVersionSameStateNoOp(AppointmentStatus from)
    {
        for (AppointmentStatus to : AppointmentStatus.values())
        {
            prepare();
            var original = existing(from, now.minusSeconds(1), 1);
            boolean allowed = from == to || switch (from)
            {
                case SCHEDULED -> List.of(AppointmentStatus.ARRIVED, AppointmentStatus.NO_SHOW,
                    AppointmentStatus.CANCELLED).contains(to);
                case ARRIVED -> to == AppointmentStatus.IN_PROGRESS || to == AppointmentStatus.CANCELLED;
                case IN_PROGRESS -> to == AppointmentStatus.COMPLETED;
                default -> false;
            };
            var request = new UpdateAppointmentStatusRequest(1L, to, null);
            if (!allowed)
            {
                assertThrows(AppointmentService.TransitionInvalid.class, () -> service.status(original.id(), request));
                verify(repository, never()).update(any(), anyLong());
            } else
            {
                var response = service.status(original.id(), request);
                assertEquals(to, response.status());
                assertEquals(from == to ? 1 : 2, response.version());
                if (from == to)
                {
                    verify(eventRepository, never()).insertEvent(any());
                    verify(audit, never()).recordEvent(any(), anyString(), any(), anyString(), any());
                } else
                {
                    verify(eventRepository).insertEvent(any());
                    verify(audit).recordEvent(cabinet, "appointment", original.id(), "UPDATE", null);
                }
            }
        }
    }

    @Test
    void noShowRequiresStrictlyAfterStartAndAllowedChoicesReflectTime()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now, 1);
        assertFalse(service.get(original.id()).allowedNextStatuses().contains(AppointmentStatus.NO_SHOW));
        assertThrows(AppointmentService.TransitionInvalid.class,
            () -> service.status(original.id(), new UpdateAppointmentStatusRequest(1L,
                AppointmentStatus.NO_SHOW, null)));
        var future = existing(AppointmentStatus.SCHEDULED, now.plusSeconds(1), 1);
        UUID id = future.id();
        assertThrows(AppointmentService.TransitionInvalid.class,
            () -> service.status(id, new UpdateAppointmentStatusRequest(1L, AppointmentStatus.NO_SHOW, null)));
    }

    @Test
    void historyReturnsBoundedVersionMetadataAndAuditsTheAppointment()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 2);
        var event = new AppointmentEvent(UUID.randomUUID(), original.id(), 2, "EDITED", actor,
            "OWNER", now, original.startsAt(), original.endsAt(), original.status(), original.startsAt(),
            original.endsAt(), original.status(), List.of("notes"));
        when(eventRepository.countHistory(original.id())).thenReturn(3L);
        when(eventRepository.history(original.id(), 1, 2)).thenReturn(List.of(event));
        var response = service.history(original.id(), 1, 2);
        assertEquals(3, response.totalElements());
        assertEquals(2, response.totalPages());
        assertEquals(1, response.page());
        assertEquals(List.of("notes"), response.content().getFirst().changedFields());
        assertEquals(2, response.content().getFirst().version());
        verify(audit).recordEvent(cabinet, "appointment", original.id(), "VIEW", null);
        assertThrows(AppointmentService.InvalidInput.class, () -> service.history(original.id(), 0, 0));
    }

    @Test
    void archivedPatientCannotBeRescheduledButCanProgressOrCancel()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 1);
        when(repository.lockPatient(patient)).thenReturn(true);
        assertThrows(AppointmentService.PatientUnavailable.class,
            () -> service.update(original.id(), patch(1L, Map.of("durationMinutes", 60))));
        assertEquals(AppointmentStatus.CANCELLED,
            service.status(original.id(), new UpdateAppointmentStatusRequest(1L,
                AppointmentStatus.CANCELLED, " Fictional cancellation ")).status());
    }

    @Test
    void archivedPatientCanReceiveTextOnlyEditWithoutChangingItsReservation()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 1);
        when(repository.lockPatient(patient)).thenReturn(true);
        var response = service.update(original.id(), patch(1L, Map.of("notes", "Revised fictional note")));
        assertEquals(2, response.version());
        assertEquals(original.startsAt(), response.startsAt());
        assertEquals(original.endsAt(), response.endsAt());
        var capture = org.mockito.ArgumentCaptor.forClass(AppointmentEvent.class);
        verify(eventRepository).insertEvent(capture.capture());
        assertEquals("EDITED", capture.getValue().eventKind());
        assertEquals(List.of("notes"), capture.getValue().changedFields());
    }

    @Test
    void foreignOrMissingAppointmentIsNotFoundAndAuditFailureIsNotSuccessful()
    {
        assertThrows(AppointmentService.NotFound.class, () -> service.get(UUID.randomUUID()));
        var original = existing(AppointmentStatus.SCHEDULED, now.minusSeconds(3600), 1);
        doThrow(new IllegalStateException("synthetic private failure")).when(audit)
            .recordEvent(eq(cabinet), eq("appointment"), eq(original.id()), eq("UPDATE"), isNull());
        assertThrows(IllegalStateException.class,
            () -> service.update(original.id(), patch(1L, Map.of("notes", "changed"))));
    }

    @Test
    void historyInsertFailureReportsTheProposedWriteAndKeepsTheUntranslatedCause()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now, 1);
        var driver = new SQLException("Fictional event insert failure", "23514");
        var failure = new DataIntegrityViolationException("Fictional history rejection", driver);
        doThrow(failure).when(eventRepository).insertEvent(any());
        try (var logs = AuditFailureLogCapture.open())
        {
            var rejected = assertThrows(DataIntegrityViolationException.class,
                () -> service.update(original.id(), patch(1, Map.of("notes", "Fictional revised clinical note"))));
            assertSame(failure, rejected);
            var event = logs.event(null, "APPOINTMENT_WRITE_FAILED", "stage=HISTORY_INSERT", "operation=UPDATE",
                "entityId=" + original.id(), "patientId=" + patient, "actorId=" + actor,
                "notes=Fictional revised clinical note");
            var stack = event.getThrowableProxy();
            assertNotNull(stack);
            assertEquals(failure.getClass().getName(), stack.getClassName());
            assertNotNull(stack.getCause());
            assertEquals(driver.getMessage(), stack.getCause().getMessage());
        }
        verify(audit, never()).recordEvent(any(), anyString(), any(), anyString(), any());
    }

    @Test
    void creationHistoryFailureIsNotReportedAsAnAppointmentInsert()
    {
        var driver = new SQLException("Fictional creation history failure", "23514");
        var failure = new DataIntegrityViolationException("Fictional event rejection", driver);
        doThrow(failure).when(eventRepository).insertEvent(any());
        try (var logs = AuditFailureLogCapture.open())
        {
            assertSame(failure, assertThrows(DataIntegrityViolationException.class, () -> service.create(create())));
            var entry = logs.event(null, "APPOINTMENT_WRITE_FAILED", "stage=HISTORY_INSERT", "operation=CREATE",
                "actorId=" + actor, "patientId=" + patient);
            assertEquals(driver.getMessage(), entry.getThrowableProxy().getCause().getMessage());
        }
        verify(audit, never()).recordEvent(any(), anyString(), any(), anyString(), any());
    }

    @Test
    void appointmentUnavailableLogsWriteDiagnosticWhileSkippingStackForJdbcCauseAndIgnoresExpectedConflicts()
    {
        var original = existing(AppointmentStatus.SCHEDULED, now, 1);
        var jdbcUnavailable = new AppointmentUnavailable(new SQLException("Fictional driver outage", "08006"));
        doThrow(jdbcUnavailable).when(repository).update(any(), eq(1L));
        try (var logs = AuditFailureLogCapture.open())
        {
            assertSame(jdbcUnavailable, assertThrows(AppointmentUnavailable.class,
                () -> service.update(original.id(), patch(1, Map.of("notes", "Fictional unavailable note")))));
            var entry = logs.event(null, "APPOINTMENT_WRITE_FAILED", "stage=APPOINTMENT_UPDATE",
                "operation=UPDATE", "entityId=" + original.id(), "patientId=" + patient,
                "notes=Fictional unavailable note");
            assertNull(entry.getThrowableProxy());
        }

        var readinessUnavailable = new AppointmentUnavailable();
        doThrow(readinessUnavailable).when(settings).requireReady();
        try (var logs = AuditFailureLogCapture.open())
        {
            assertSame(readinessUnavailable, assertThrows(AppointmentUnavailable.class,
                () -> service.create(create())));
            var entry = logs.event(null, "APPOINTMENT_WRITE_FAILED", "stage=READINESS", "operation=CREATE");
            assertNotNull(entry.getThrowableProxy());
            assertEquals(AppointmentUnavailable.class.getName(), entry.getThrowableProxy().getClassName());
        }

        var diagnostic = new AppointmentWriteDiagnostics("UPDATE", actor, cabinet);
        diagnostic.stage = "APPOINTMENT_UPDATE";
        diagnostic.row = original;
        try (var logs = AuditFailureLogCapture.open())
        {
            diagnostic.failed(new AppointmentConflict());
            diagnostic.failed(new AppointmentStale());
            diagnostic.failed(new AppointmentPatientNotFound());
            diagnostic.failed(new AppointmentSetupRequired());
            diagnostic.failed(new AppointmentTimeZoneLocked());
            diagnostic.failed(readinessUnavailable);
            logs.event(null, "APPOINTMENT_WRITE_FAILED", "stage=APPOINTMENT_UPDATE",
                "entityId=" + original.id());
        }
    }

    private CreateAppointmentRequest create()
    {
        return new CreateAppointmentRequest(patient, "2026-12-01T09:00", null, 30, null, null);
    }

    private UpdateAppointmentRequest patch(long version, Map<String, Object> fields)
    {
        Map<String, Object> values = new HashMap<>(fields);
        values.put("version", version);
        return new UpdateAppointmentRequest(values);
    }

    private AppointmentRow existing(AppointmentStatus status, Instant start, long version)
    {
        var row = row(UUID.randomUUID(), status, start, version);
        when(repository.find(row.id())).thenReturn(row);
        when(repository.lock(row.id(), patient)).thenReturn(row);
        return row;
    }

    private AppointmentRow row(UUID id, AppointmentStatus status, Instant start, long version)
    {
        return new AppointmentRow(id, patient, "P-FICTIONAL", "Fictional", "Patient", null,
            start, start.plusSeconds(1800), 30, status, "Fictional reason", "Fictional notes", null,
            version, now.minusSeconds(7200), now.minusSeconds(7200), actor, actor);
    }
}

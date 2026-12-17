package com.docukore.cabinet.appointment;

import com.docukore.audit.AuditService;
import com.docukore.cabinet.access.CabinetAuthorizationService;
import com.docukore.cabinet.access.Permission;
import com.docukore.identity.CurrentAccount;
import com.docukore.tenant.AuthorizedCabinetAccessWithPermissions;
import com.docukore.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Authorized cabinet agenda orchestration on the existing tenant transaction boundary. */
@Service
class AppointmentService
{
    /** Wire precision is the same minute precision accepted by AgendaTime. */
    private static final DateTimeFormatter LOCAL_START = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm");
    /** Joined tenant persistence, including database-enforced overlap protection. */
    private final AppointmentRepository repository;
    /** Trusted authenticated actor resolver. */
    private final CurrentAccount currentAccount;
    /** Fresh cabinet authority, never client-supplied context. */
    private final CabinetAuthorizationService authorization;
    /** Existing gateway establishes tenant scope before any tenant transaction. */
    private final AuthorizedCabinetAccessWithPermissions cabinetAccess;
    /** Value-free business audit joins effective mutations. */
    private final AuditService audit;
    /** Writes must use READ_COMMITTED for post-lock rechecks. */
    private final TransactionTemplate writes;
    /** Stable snapshots keep page content and totals consistent. */
    private final TransactionTemplate reads;
    /** Injectable instant source; the system/browser zone is never used. */
    private final Clock clock;

    AppointmentService(AppointmentRepository repository, CurrentAccount currentAccount,
        CabinetAuthorizationService authorization, AuthorizedCabinetAccessWithPermissions cabinetAccess,
        AuditService audit, @Qualifier("transactionManager") PlatformTransactionManager manager, Clock clock)
    {
        this.repository = repository;
        this.currentAccount = currentAccount;
        this.authorization = authorization;
        this.cabinetAccess = cabinetAccess;
        this.audit = audit;
        this.clock = clock;
        writes = new TransactionTemplate(manager);
        writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        reads = new TransactionTemplate(manager);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        reads.setReadOnly(true);
    }

    AgendaContextResponse context()
    {
        return read(() ->
        {
            repository.requireReady();
            var result = contextFor(repository.timeZone());
            audit("cabinet", cabinet(), "VIEW");
            return result;
        });
    }

    AgendaContextResponse setTimeZone(AgendaTimeZoneRequest request)
    {
        return write("SET_TIME_ZONE", diagnostic ->
        {
            request.validate();
            diagnostic.input = () -> "timeZone=" + request.timeZone();
            diagnostic.stage = "READINESS";
            repository.requireReady();
            diagnostic.stage = "AUTHORIZATION";
            if (!authorization.isOwner(cabinet(), currentAccount.requireId()))
            {
                throw new AccessDeniedException("Agenda timezone setup is denied");
            }
            diagnostic.stage = "TIME_ZONE_LOCK";
            String previous = repository.lockTimeZone();
            diagnostic.stage = "AUTHORIZATION";
            requireWrite();
            diagnostic.stage = "TIME_ZONE_UPDATE";
            String selected = repository.setTimeZone(request.timeZone());
            if (!Objects.equals(previous, selected))
            {
                diagnostic.stage = "AUDIT_INSERT";
                audit("cabinet", cabinet(), "UPDATE");
            }
            diagnostic.stage = "CONTEXT_READ";
            return contextFor(selected);
        });
    }

    AppointmentPageResponse day(String date, int page, int size)
    {
        pagination(page, size);
        return read(() ->
        {
            repository.requireReady();
            String zone = configuredTimeZone();
            String selected = date == null ? LocalDate.now(clock.withZone(AgendaTime.requireTimeZone(zone)))
                .toString() : date;
            AgendaTime.DayBoundaries boundaries;
            try
            {
                boundaries = AgendaTime.dayBoundaries(selected, zone);
            } catch (IllegalArgumentException failure)
            {
                throw new InvalidInput();
            }
            long total = repository.countDay(boundaries);
            Instant at = clock.instant();
            var content = repository.findDay(boundaries, page, size).stream()
                .map(row -> AppointmentPageResponse.Row.from(response(row, zone, at))).toList();
            audit("cabinet", cabinet(), "VIEW");
            return new AppointmentPageResponse(content, page, size, total, pages(total, size),
                LocalDate.parse(selected), zone, boundaries.dayStart(), boundaries.dayEnd());
        });
    }

    AppointmentResponse create(CreateAppointmentRequest request)
    {
        return write("CREATE", diagnostic ->
        {
            request.validate();
            diagnostic.input = () -> "requestedPatientId=" + request.patientId() + " localStart=" + request.localStart()
                + " utcOffset=" + request.utcOffset() + " durationMinutes=" + request.durationMinutes()
                + " reason=" + request.reason() + " notes=" + request.notes();
            diagnostic.stage = "READINESS";
            repository.requireReady();
            diagnostic.stage = "TIME_ZONE_LOCK";
            String zone = repository.lockConfiguredTimeZone();
            var resolved = resolve(request.localStart(), request.utcOffset(), zone, request.durationMinutes());
            diagnostic.stage = "PATIENT_LOCK";
            if (repository.lockPatient(request.patientId()))
            {
                throw new PatientUnavailable();
            }
            diagnostic.stage = "AUTHORIZATION";
            requireWrite();
            UUID actor = currentAccount.requireId();
            Instant at = timestamp();
            var row = new AppointmentRepository.Row(UUID.randomUUID(), request.patientId(), null, null, null, null,
                resolved.startsAt(), resolved.endsAt(), request.durationMinutes(), AppointmentStatus.SCHEDULED,
                optional(request.reason(), 255), optional(request.notes(), 2000), null, 1, at, at, actor, actor);
            diagnostic.row = row;
            diagnostic.stage = "APPOINTMENT_INSERT";
            repository.insert(row);
            event(null, row, "CREATED", List.of("starts_at", "ends_at", "duration_minutes", "status",
                "reason", "notes"), diagnostic);
            diagnostic.stage = "AUDIT_INSERT";
            audit("appointment", row.id(), "CREATE");
            diagnostic.stage = "RESULT_READ";
            return response(required(row.id()), zone, clock.instant());
        });
    }

    AppointmentResponse get(UUID id)
    {
        return read(() ->
        {
            repository.requireReady();
            var row = required(id);
            String zone = configuredTimeZone();
            audit("appointment", id, "VIEW");
            return response(row, zone, clock.instant());
        });
    }

    AppointmentResponse update(UUID id, UpdateAppointmentRequest request)
    {
        return write("UPDATE", diagnostic ->
        {
            request.validate();
            diagnostic.input = () -> "requestedId=" + id + " version=" + request.version()
                + " localStart=" + request.localStart() + " utcOffset=" + request.utcOffset()
                + " durationMinutes=" + request.durationMinutes() + " reason=" + request.reason()
                + " notes=" + request.notes();
            diagnostic.stage = "READINESS";
            repository.requireReady();
            diagnostic.stage = "TIME_ZONE_READ";
            String zone = configuredTimeZone();
            diagnostic.stage = "APPOINTMENT_READ";
            var original = required(id);
            diagnostic.row = original;
            diagnostic.stage = "PATIENT_LOCK";
            boolean archived = repository.lockPatient(original.patientId());
            diagnostic.stage = "APPOINTMENT_LOCK";
            original = locked(id, original.patientId());
            diagnostic.stage = "AUTHORIZATION";
            requireWrite();
            version(original, request.version());
            if (original.status() != AppointmentStatus.SCHEDULED)
            {
                throw new TransitionInvalid();
            }
            var local = original.startsAt().atZone(AgendaTime.requireTimeZone(zone));
            int duration = request.has("durationMinutes") ? request.durationMinutes() : original.durationMinutes();
            var resolved = request.has("localStart")
                ? resolve(request.localStart(), request.utcOffset(), zone, duration)
                : new AgendaTime.ResolvedTime(original.startsAt(),
                    original.startsAt().plus(duration, ChronoUnit.MINUTES), local.getOffset());
            String reason = request.has("reason") ? optional(request.reason(), 255) : original.reason();
            String notes = request.has("notes") ? optional(request.notes(), 2000) : original.notes();
            List<String> changed = new ArrayList<>();
            changed(changed, "starts_at", original.startsAt(), resolved.startsAt());
            changed(changed, "ends_at", original.endsAt(), resolved.endsAt());
            changed(changed, "duration_minutes", original.durationMinutes(), duration);
            boolean rescheduled = !changed.isEmpty();
            if (rescheduled && archived)
            {
                throw new PatientUnavailable();
            }
            changed(changed, "reason", original.reason(), reason);
            changed(changed, "notes", original.notes(), notes);
            if (changed.isEmpty())
            {
                return response(original, zone, clock.instant());
            }
            var updated = revised(original, resolved.startsAt(), resolved.endsAt(), duration, original.status(),
                reason, notes, original.cancellationReason());
            persist(original, updated, rescheduled ? "RESCHEDULED" : "EDITED", changed, diagnostic);
            return response(updated, zone, clock.instant());
        });
    }

    AppointmentResponse status(UUID id, UpdateAppointmentStatusRequest request)
    {
        return write("STATUS", diagnostic ->
        {
            request.validate();
            diagnostic.input = () -> "requestedId=" + id + " version=" + request.version() + " status="
                + request.status() + " cancellationReason=" + request.cancellationReason();
            diagnostic.stage = "READINESS";
            repository.requireReady();
            diagnostic.stage = "TIME_ZONE_READ";
            String zone = configuredTimeZone();
            diagnostic.stage = "APPOINTMENT_READ";
            var original = required(id);
            diagnostic.row = original;
            diagnostic.stage = "PATIENT_LOCK";
            repository.lockPatient(original.patientId());
            diagnostic.stage = "APPOINTMENT_LOCK";
            original = locked(id, original.patientId());
            diagnostic.stage = "AUTHORIZATION";
            requireWrite();
            version(original, request.version());
            if (original.status() == request.status())
            {
                return response(original, zone, clock.instant());
            }
            if (!nextStatuses(original, clock.instant()).contains(request.status()))
            {
                throw new TransitionInvalid();
            }
            String cancellation = optional(request.cancellationReason(), 255);
            var updated = revised(original, original.startsAt(), original.endsAt(), original.durationMinutes(),
                request.status(), original.reason(), original.notes(), cancellation);
            List<String> changed = new ArrayList<>(List.of("status"));
            changed(changed, "cancellation_reason", original.cancellationReason(), cancellation);
            persist(original, updated, "STATUS_CHANGED", changed, diagnostic);
            return response(updated, zone, clock.instant());
        });
    }

    AppointmentHistoryResponse history(UUID id, int page, int size)
    {
        pagination(page, size);
        return read(() ->
        {
            repository.requireReady();
            required(id);
            long total = repository.countHistory(id);
            var content = repository.history(id, page, size).stream().map(event ->
                new AppointmentHistoryResponse.Event(event.id(), event.appointmentId(), event.version(),
                    event.eventKind(), event.actorId(), event.actorRole(), event.occurredAt(),
                    event.previousStartsAt(), event.previousEndsAt(), event.previousStatus(), event.newStartsAt(),
                    event.newEndsAt(), event.newStatus(), event.changedFields())).toList();
            audit("appointment", id, "VIEW");
            return new AppointmentHistoryResponse(content, page, size, total, pages(total, size));
        });
    }

    private void persist(AppointmentRepository.Row original, AppointmentRepository.Row updated,
        String kind, List<String> changed, AppointmentWriteDiagnostics diagnostic)
    {
        diagnostic.row = updated;
        diagnostic.stage = "APPOINTMENT_UPDATE";
        repository.update(updated, original.version());
        event(original, updated, kind, changed, diagnostic);
        diagnostic.stage = "AUDIT_INSERT";
        audit("appointment", updated.id(), "UPDATE");
    }

    private void event(AppointmentRepository.Row previous, AppointmentRepository.Row updated,
        String kind, List<String> changed, AppointmentWriteDiagnostics diagnostic)
    {
        diagnostic.stage = "HISTORY_ATTRIBUTION";
        UUID actor = currentAccount.requireId();
        var entry = new AppointmentRepository.Event(UUID.randomUUID(), updated.id(), updated.version(),
            kind, actor, authorization.isOwner(cabinet(), actor) ? "OWNER" : "MEMBER", updated.updatedAt(),
            previous == null ? null : previous.startsAt(), previous == null ? null : previous.endsAt(),
            previous == null ? null : previous.status(), updated.startsAt(), updated.endsAt(), updated.status(),
            List.copyOf(changed));
        diagnostic.stage = "HISTORY_INSERT";
        repository.insertEvent(entry);
    }

    private AppointmentRepository.Row revised(AppointmentRepository.Row row, Instant start, Instant end,
        int duration, AppointmentStatus status, String reason, String notes, String cancellation)
    {
        Instant at = timestamp();
        if (at.isBefore(row.updatedAt()))
        {
            at = row.updatedAt();
        }
        return new AppointmentRepository.Row(row.id(), row.patientId(), row.patientNumber(), row.firstName(),
            row.familyName(), row.phone(), start, end, duration, status, reason, notes, cancellation,
            Math.addExact(row.version(), 1), row.createdAt(), at, row.createdBy(), currentAccount.requireId());
    }

    private AppointmentResponse response(AppointmentRepository.Row row, String zone, Instant at)
    {
        var local = row.startsAt().atZone(AgendaTime.requireTimeZone(zone));
        return new AppointmentResponse(row.id(), new AppointmentResponse.PatientSummary(row.patientId(),
            row.patientNumber(), row.firstName(), row.familyName(), row.phone()), row.startsAt(), row.endsAt(),
            LOCAL_START.format(local), local.getOffset().getId(), row.durationMinutes(), row.status(), row.version(),
            row.createdAt(), row.updatedAt(), zone, nextStatuses(row, at), row.reason(), row.notes(),
            row.cancellationReason());
    }

    private static List<AppointmentStatus> nextStatuses(AppointmentRepository.Row row, Instant at)
    {
        return switch (row.status())
        {
            case SCHEDULED -> at.isAfter(row.startsAt())
                ? List.of(AppointmentStatus.ARRIVED, AppointmentStatus.NO_SHOW, AppointmentStatus.CANCELLED)
                : List.of(AppointmentStatus.ARRIVED, AppointmentStatus.CANCELLED);
            case ARRIVED -> List.of(AppointmentStatus.IN_PROGRESS, AppointmentStatus.CANCELLED);
            case IN_PROGRESS -> List.of(AppointmentStatus.COMPLETED);
            default -> List.of();
        };
    }

    private AgendaContextResponse contextFor(String zone)
    {
        UUID actor = currentAccount.requireId();
        UUID cabinet = cabinet();
        return new AgendaContextResponse(zone, zone == null ? null
            : LocalDate.now(clock.withZone(AgendaTime.requireTimeZone(zone))),
            authorization.hasPermission(cabinet, actor, Permission.READ_WRITE), authorization.isOwner(cabinet, actor));
    }

    private String configuredTimeZone()
    {
        String zone = repository.timeZone();
        if (zone == null)
        {
            throw new AppointmentRepository.SetupRequired();
        }
        return zone;
    }

    private AppointmentRepository.Row required(UUID id)
    {
        var row = repository.find(id);
        if (row == null)
        {
            throw new NotFound();
        }
        return row;
    }

    private AppointmentRepository.Row locked(UUID id, UUID patient)
    {
        var row = repository.lock(id, patient);
        if (row == null)
        {
            throw new NotFound();
        }
        return row;
    }

    private void requireWrite()
    {
        UUID actor = currentAccount.requireId();
        UUID cabinet = cabinet();
        if (!authorization.hasPermission(cabinet, actor, Permission.READ_WRITE))
        {
            throw new AccessDeniedException("Appointment write is denied");
        }
    }

    private UUID cabinet()
    {
        return cabinet(currentAccount.requireId());
    }

    private UUID cabinet(UUID actor)
    {
        UUID resolved = authorization.requireSoleAvailableCabinet(actor);
        if (TenantContext.isPresent() && !TenantContext.requireCabinetId().equals(resolved))
        {
            throw new AccessDeniedException("Appointment cabinet access changed");
        }
        return resolved;
    }

    private <T> T read(Supplier<T> action)
    {
        UUID cabinet = cabinet();
        return cabinetAccess.executeRead(cabinet, () -> reads.execute(status -> action.get()));
    }

    private <T> T write(String operation, Function<AppointmentWriteDiagnostics, T> action)
    {
        UUID actor = currentAccount.requireId();
        UUID cabinet = cabinet(actor);
        return cabinetAccess.executeWrite(cabinet, () ->
        {
            var diagnostic = new AppointmentWriteDiagnostics(operation, actor, cabinet);
            try
            {
                return writes.execute(status ->
                {
                    T result = action.apply(diagnostic);
                    diagnostic.stage = "TRANSACTION_COMMIT";
                    return result;
                });
            } catch (RuntimeException failure)
            {
                diagnostic.failed(failure);
                throw failure;
            }
        });
    }

    private void audit(String type, UUID id, String operation)
    {
        audit.recordEvent(cabinet(), type, id, operation, null);
    }

    private Instant timestamp()
    {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static AgendaTime.ResolvedTime resolve(String local, String offset, String zone, int duration)
    {
        try
        {
            return AgendaTime.resolve(local, offset, zone, duration);
        } catch (AgendaTime.AmbiguousTimeException ambiguous)
        {
            throw ambiguous;
        } catch (IllegalArgumentException failure)
        {
            throw new InvalidInput();
        }
    }

    private static String optional(String text, int maximum)
    {
        AppointmentInput.text(text, maximum);
        return text == null || text.isBlank() ? null : text.strip();
    }

    private static void changed(List<String> fields, String field, Object before, Object after)
    {
        if (!Objects.equals(before, after))
        {
            fields.add(field);
        }
    }

    private static void version(AppointmentRepository.Row row, long expected)
    {
        if (row.version() != expected)
        {
            throw new Stale();
        }
    }

    private static void pagination(int page, int size)
    {
        if (page < 0 || size < 1 || size > 100)
        {
            throw new InvalidInput();
        }
    }

    private static int pages(long total, int size)
    {
        return (int) Math.min(Integer.MAX_VALUE, total / size + (total % size == 0 ? 0 : 1));
    }

    /** Invalid public appointment input, distinct from internal audit/programming errors. */
    static final class InvalidInput extends RuntimeException
    {
    }

    /** Missing and foreign appointment identities deliberately share the same safe response. */
    static final class NotFound extends RuntimeException
    {
    }

    /** The exact database scheduling invariant rejected an overlapping interval. */
    static final class Conflict extends RuntimeException
    {
    }

    /** Submitted version is not the current locked version. */
    static final class Stale extends RuntimeException
    {
    }

    /** Requested lifecycle edit is not permitted from the current state/time. */
    static final class TransitionInvalid extends RuntimeException
    {
    }

    /** Archived patients cannot receive new or rescheduled bookings. */
    static final class PatientUnavailable extends RuntimeException
    {
    }
}

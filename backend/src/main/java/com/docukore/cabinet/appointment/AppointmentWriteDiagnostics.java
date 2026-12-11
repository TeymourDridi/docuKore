package com.docukore.cabinet.appointment;

import com.docukore.audit.AuditInsertFailure;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.tenant.TenantContext;
import jakarta.persistence.PersistenceException;
import org.postgresql.util.PSQLException;
import org.slf4j.Logger;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Failure context local to one authorized write; never added to the business audit or HTTP response. */
final class AppointmentWriteDiagnostics
{
    /** Only the explicitly private destination may receive clinical values or database failures. */
    private static final Logger LOG = PrivateDiagnostics.logger("appointment");
    /** Fixed application operation, not a request value. */
    private final String operation;
    /** Authenticated actor resolved before entering the gateway. */
    private final UUID actor;
    /** Cabinet selected by the authorization service. */
    private final UUID cabinet;
    /** Current boundary; successful callback return precedes transaction completion. */
    String stage = "TRANSACTION_BEGIN";
    /** Only known, validated command fields, rendered only on a persistence failure. */
    Supplier<String> input;
    /** Latest server-resolved or proposed row, never the raw request. */
    AppointmentRepository.Row row;

    AppointmentWriteDiagnostics(String operation, UUID actor, UUID cabinet)
    {
        this.operation = operation;
        this.actor = actor;
        this.cabinet = cabinet;
    }

    void failed(RuntimeException failure)
    {
        boolean audit = AuditInsertFailure.isIn(failure);
        if (!audit && !(failure instanceof AppointmentRepository.Unavailable)
            && !(failure instanceof DataAccessException) && !(failure instanceof PersistenceException)
            && !(failure instanceof TransactionException))
        {
            return; // Validation, authorization and expected lifecycle conflicts are not storage outages.
        }
        boolean jdbc = failure instanceof AppointmentRepository.Unavailable
            && failure.getCause() instanceof SQLException;
        LOG.error("event=APPOINTMENT_WRITE_FAILED operation={} stage={} cabinetId={} schema={} actorId={} "
            + "entityId={} patientId={} startsAt={} endsAt={} status={} version={} reason={} notes={} "
            + "cancellationReason={} input={}", operation, audit ? "AUDIT_INSERT" : stage, cabinet,
            TenantContext.isPresent() ? TenantContext.getSchemaName() : null, actor, row == null ? null : row.id(),
            row == null ? null : row.patientId(), row == null ? null : row.startsAt(),
            row == null ? null : row.endsAt(), row == null ? null : row.status(), row == null ? null : row.version(),
            row == null ? null : row.reason(), row == null ? null : row.notes(),
            row == null ? null : row.cancellationReason(), input == null ? null : input.get(),
            audit || jdbc ? null : failure);
    }

    static void jdbcFailed(String stage, String sql, SQLException failure, boolean overlap)
    {
        var server = failure instanceof PSQLException pg ? pg.getServerErrorMessage() : null;
        var log = overlap ? LOG.atDebug() : LOG.atError();
        log.setCause(failure).log("event=APPOINTMENT_JDBC_FAILED stage={} cabinetId={} schema={} "
            + "sqlState={} vendorCode={} constraint={} table={} column={} sql={} message={}", stage,
            TenantContext.requireCabinetId(), TenantContext.getSchemaName(), failure.getSQLState(),
            failure.getErrorCode(), server == null ? null : server.getConstraint(),
            server == null ? null : server.getTable(), server == null ? null : server.getColumn(), sql,
            failure.getMessage());
        if (failure.getNextException() != null)
        {
            Set<SQLException> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            seen.add(failure);
            for (SQLException next = failure.getNextException(); next != null && seen.add(next);
                next = next.getNextException())
            {
                (overlap ? LOG.atDebug() : LOG.atError()).setCause(next)
                    .log("event=APPOINTMENT_JDBC_NEXT_EXCEPTION stage={} sqlState={} vendorCode={} message={}",
                        stage, next.getSQLState(), next.getErrorCode(), next.getMessage());
            }
        }
    }
}

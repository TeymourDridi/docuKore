package com.docukore.cabinet.patient;

import com.docukore.audit.AuditInsertFailure;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import org.hibernate.JDBCException;
import org.hibernate.exception.ConstraintViolationException;
import org.postgresql.util.PSQLException;
import org.slf4j.Logger;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;

/** Tracks one patient creation from transaction acquisition through completion; not used for document operations. */
final class PatientCreationDiagnostics
{
    /** No class logger or ordinary fallback for clinical context. */
    private static final Logger LOG = PrivateDiagnostics.logger("patient");
    /** Trusted transaction scope. */
    private final UUID cabinet;
    /** Backend-resolved schema, never an HTTP field. */
    private final String schema;
    /** Authenticated creator. */
    private final UUID actor;
    /** Current stage in this invocation only. */
    String stage = "TRANSACTION_BEGIN";
    /** Actual application SQL when the failed stage uses a native query. */
    String sql;
    /** Allocated identity, once known. */
    UUID patientId;
    /** Cabinet-local creation number, once allocated. */
    String patientNumber;

    PatientCreationDiagnostics(UUID cabinet, String schema, UUID actor)
    {
        this.cabinet = cabinet;
        this.schema = schema;
        this.actor = actor;
    }

    // Only the named patient-number constraint maps to NumberConflict; all other failures are rethrown as-is.
    boolean failed(CreatePatientRequest request, String normalizedPhone, RuntimeException failure)
    {
        boolean audit = AuditInsertFailure.isIn(failure);
        String statement = sql;
        SQLException driver = null;
        String constraint = null;
        if (!audit)
        {
            Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause())
            {
                if (cause instanceof ConstraintViolationException violation)
                {
                    constraint = violation.getConstraintName();
                }
                if (cause instanceof JDBCException jdbc && jdbc.getSQL() != null)
                {
                    statement = jdbc.getSQL();
                }
                if (cause instanceof SQLException sqlFailure && driver == null)
                {
                    driver = sqlFailure;
                }
            }
        }
        var server = driver instanceof PSQLException pg ? pg.getServerErrorMessage() : null;
        LOG.error("event=PATIENT_CREATE_FAILED operation=CREATE stage={} cabinetId={} schema={} actorId={} "
            + "entityId={} patientNumber={} firstName={} familyName={} phone={} normalizedPhone={} "
            + "dateOfBirth={} initialNote={} sqlState={} vendorCode={} constraint={} table={} column={} sql={}",
            audit ? "AUDIT_INSERT" : stage, cabinet, schema, actor, patientId, patientNumber, request.firstName(),
            request.familyName(), request.phone(), normalizedPhone, request.dateOfBirth(), request.initialNote(),
            driver == null ? null : driver.getSQLState(), driver == null ? null : driver.getErrorCode(),
            server == null ? constraint : server.getConstraint(), server == null ? null : server.getTable(),
            server == null ? null : server.getColumn(), statement, audit ? null : failure);
        if (driver != null && driver.getNextException() != null)
        {
            Set<SQLException> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            seen.add(driver);
            for (SQLException next = driver.getNextException(); next != null && seen.add(next);
                next = next.getNextException())
            {
                LOG.error("event=PATIENT_CREATE_JDBC_NEXT_EXCEPTION stage={} entityId={} sqlState={} vendorCode={} "
                    + "message={}", stage, patientId, next.getSQLState(), next.getErrorCode(), next.getMessage(), next);
            }
        }
        return "unique_patient_number".equals(constraint);
    }
}

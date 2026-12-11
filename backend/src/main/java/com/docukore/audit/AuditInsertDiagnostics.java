package com.docukore.audit;

import com.docukore.cabinet.patient.document.DocumentFailureProjection;
import com.docukore.cabinet.patient.document.PatientDocumentPersistenceFailure;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import org.hibernate.Session;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.Logger;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.UUID;

/** Failure-only instrumentation: never writes audit history, changes tenant scope or completes a transaction. */
final class AuditInsertDiagnostics
{
    /** One event at the JDBC boundary; the active diagnostic appenders own delivery. */
    static final Logger LOG = PrivateDiagnostics.logger("audit");

    private AuditInsertDiagnostics()
    {
    }

    static AuditInsertFailure rejected(Session session, AuditEvent event, String schema, String sql,
        String stage, String reason, SQLException driver)
    {
        boolean document = "document".equals(event.entityType());
        var rejection = new AuditInsertFailure("Audit insert failed at " + stage + ": " + reason,
            document && driver != null ? new PatientDocumentPersistenceFailure(false, driver) : driver);
        Throwable original = driver == null ? rejection : driver;
        Boolean rollbackOnly = null;
        try
        {
            var transaction = session.getTransaction();
            transaction.markRollbackOnly();
            rollbackOnly = transaction.getRollbackOnly();
        } catch (RuntimeException markFailure)
        {
            // The REQUIRED service boundary still sees the rejection. Never replace the original JDBC failure.
            original.addSuppressed(markFailure);
        }
        boolean observable = TransactionSynchronizationManager.isSynchronizationActive();
        String requestId = MDC.get("requestId");
        if (observable)
        {
            observeCompletion(requestId, event.id(), event.entityId(), event.cabinetId(), schema);
        }
        if (document)
        {
            LOG.error("event=AUDIT_INSERT_FAILED requestId={} stage={} cabinetId={} schema={} actorId={} actorRole={} "
                + "auditId={} entityType=document entityId={} operation={} transactionActive={} rollbackOnly={} "
                + "transactionOutcome={} sql={} database={}", requestId, stage, event.cabinetId(), schema,
                event.userId(), event.userRole(), event.id(), event.entityId(), event.operation(),
                TransactionSynchronizationManager.isActualTransactionActive(), rollbackOnly,
                observable ? "PENDING" : "UNKNOWN", sql, DocumentFailureProjection.render(original));
            return rejection;
        }
        ServerErrorMessage server = serverError(driver);
        LOG.error("event=AUDIT_INSERT_FAILED requestId={} stage={} cabinetId={} schema={} actorId={} actorRole={} "
            + "auditId={} entityType={} entityId={} operation={} changedFields={} previousValues={} newValues={} "
            + "metadata={} ipAddress={} sqlState={} vendorCode={} constraint={} table={} column={} "
            + "transactionActive={} rollbackOnly={} transactionOutcome={} sql={} exceptionClass={} message={}",
            requestId, stage, event.cabinetId(), schema, event.userId(), event.userRole(), event.id(),
            event.entityType(), event.entityId(), event.operation(), event.changedFields(), event.previousValues(),
            event.newValues(), event.metadata(), event.ipAddress(), driver == null ? null : driver.getSQLState(),
            driver == null ? null : driver.getErrorCode(), server == null ? null : server.getConstraint(),
            server == null ? null : server.getTable(), server == null ? null : server.getColumn(),
            TransactionSynchronizationManager.isActualTransactionActive(), rollbackOnly, observable ? "PENDING"
                : "UNKNOWN", sql, original.getClass().getName(), original.getMessage(), original);
        if (driver != null && driver.getNextException() != null)
        {
            reportNextExceptions(driver, event.id());
        }
        return rejection;
    }

    private static ServerErrorMessage serverError(SQLException failure)
    {
        return failure instanceof PSQLException postgres ? postgres.getServerErrorMessage() : null;
    }

    private static void reportNextExceptions(SQLException first, UUID auditId)
    {
        // SQLException's next chain is not necessarily part of Throwable's rendered cause/suppressed tree.
        Set<SQLException> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(first);
        for (SQLException next = first.getNextException(); next != null && seen.add(next);
            next = next.getNextException())
        {
            var server = serverError(next);
            LOG.error("event=AUDIT_JDBC_NEXT_EXCEPTION auditId={} sqlState={} vendorCode={} constraint={} table={} "
                + "column={} message={}", auditId, next.getSQLState(), next.getErrorCode(),
                server == null ? null : server.getConstraint(), server == null ? null : server.getTable(),
                server == null ? null : server.getColumn(), next.getMessage(), next);
        }
    }

    private static void observeCompletion(String requestId, UUID auditId, UUID entityId, UUID cabinetId, String schema)
    {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization()
        {
            @Override
            public void afterCompletion(int status)
            {
                String outcome = switch (status)
                {
                    case STATUS_ROLLED_BACK -> "ROLLED_BACK";
                    case STATUS_COMMITTED -> "COMMITTED";
                    default -> "UNKNOWN";
                };
                LOG.warn("event=AUDIT_TRANSACTION_COMPLETED requestId={} auditId={} entityId={} cabinetId={} "
                    + "schema={} outcome={}", requestId, auditId, entityId, cabinetId, schema, outcome);
            }
        });
    }
}

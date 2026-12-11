package com.docukore.cabinet.patient;

import com.docukore.audit.AuditInsertFailure;
import com.docukore.cabinet.patient.document.DocumentFailureProjection;
import com.docukore.cabinet.patient.document.DocumentStorageException;
import com.docukore.cabinet.patient.document.PatientDocumentPersistenceFailure;
import com.docukore.infrastructure.diagnostics.PrivateDiagnostics;
import com.docukore.tenant.TenantContext;
import org.slf4j.Logger;

import java.util.UUID;
import java.util.function.Supplier;

/** Invocation-local evidence, never authority for a journal transition or for erasing anything. */
final class PatientDocumentDiagnostics
{
    /** MDC at this destination supplies the HTTP request ID, distinct from the reservation idempotency UUID. */
    private static final Logger LOG = PrivateDiagnostics.logger("document");
    private static final String CONTEXT = "event={} stage={} outcome={} cabinetId={} schema={} actorId={} patientId={} "
        + "consultationId={} documentId={} attemptId={} uploadRequestId={} operationId={} publication={}";
    UUID cabinet;
    UUID actor;
    UUID patient;
    UUID consultation;
    UUID document;
    UUID attempt;
    UUID reservation;
    UUID operation;
    String publication;
    String stage;
    String outcome = "NOT_COMPLETED";
    private String schema;

    PatientDocumentDiagnostics(String stage, UUID cabinet, UUID actor, UUID patient)
    {
        this.cabinet = cabinet;
        this.actor = actor;
        this.patient = patient;
        at(stage);
    }

    void at(String next)
    {
        stage = next;
        captureTenant();
    }

    void captureTenant()
    {
        if (TenantContext.isPresent())
        {
            cabinet = TenantContext.requireCabinetId();
            schema = TenantContext.getSchemaName();
        }
    }

    void attempt(PatientDocumentUploadAttempt row)
    {
        document = row.documentId();
        attempt = row.id();
        // Request callers verify the writer before using this; background work has only the journaled actor.
        actor = row.actor();
    }

    <T> T observe(String event, Supplier<T> action)
    {
        try
        {
            return action.get();
        } catch (RuntimeException failure)
        {
            // Routine not-found/validation/conflict outcomes before admission are not actionable DB failures.
            if (!(failure instanceof PatientDocumentFailure || failure instanceof PatientDetailService.NotFound)
                || !"NOT_COMPLETED".equals(outcome))
            {
                failed(event, outcome, failure);
            }
            throw failure;
        }
    }

    void failed(String event, String observed, Throwable failure)
    {
        String code = failure instanceof DocumentStorageException storage ? storage.code().name()
            : failure instanceof PatientDocumentFailure clinical ? clinical.code() : "EXCEPTION";
        String evidence;
        if (AuditInsertFailure.isIn(failure))
        {
            evidence = "AUDIT_INSERT_FAILED";
        } else if (failure instanceof PatientDocumentPersistenceFailure || failure.getCause()
            instanceof PatientDocumentPersistenceFailure)
        {
            evidence = "DOCUMENT_PERSISTENCE_FAILED";
        } else
        {
            evidence = DocumentFailureProjection.render(failure);
        }
        LOG.warn(CONTEXT + " failureCode={} evidence={}", event, stage, observed, cabinet, schema, actor, patient,
            consultation, document, attempt, reservation, operation, publication, code, evidence);
    }

    void observed(String event, String result)
    {
        LOG.info(CONTEXT, event, stage, result, cabinet, schema, actor, patient, consultation, document, attempt,
            reservation, operation, publication);
    }
}

package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Provider;
import com.docukore.cabinet.patient.document.PatientDocumentDeletionStatus.Target;
import com.docukore.tenant.TenantContext;

import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Durable accepted operations retain target receipts until confirmed provider cleanup and database finalization. */
@Repository
public class PatientDocumentDeletionRepository
{
    /** Canonical tenant function selecting due deletion operations for one owner and storage provider. */
    private static final String DUE_FUNCTION = "patient_document_deletions_due";
    /** Fixed statements in the current trusted tenant transaction. */
    private final PatientDocumentPersistence db;
    /** Attempt admission fence updated atomically with deletion acceptance. */
    private final PatientDocumentAttemptRepository attempts;

    PatientDocumentDeletionRepository(PatientDocumentPersistence db, PatientDocumentAttemptRepository attempts)
    {
        this.db = db;
        this.attempts = attempts;
    }

    /**
     * Checks for an unfinished deletion under the patient lock. A different overlapping target is a conflict.
     *
     * @param patient patient whose deletion intents are checked
     * @param target requested kind of deletion
     * @param consultation selected consultation or the document's parent consultation, if any
     * @param document selected document for a single-file request, otherwise null
     * @return the receipt for the same unfinished intent, or null if a new one can be accepted
     */
    public PatientDocumentDeletionStatus pending(UUID patient, Target target, UUID consultation, UUID document)
    {
        String overlap = switch (target)
        {
            case PATIENT -> "true";
            case CONSULTATION -> "x.target_kind='PATIENT' OR x.consultation_id=? OR x.document_id IN"
                + " (SELECT d.id FROM " + db.schema() + ".patient_documents d"
                + " WHERE d.patient_id=x.patient_id AND d.consultation_id=?)";
            case DOCUMENT -> "x.target_kind='PATIENT' OR x.consultation_id=? OR x.document_id=?";
        };
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT x.id,x.target_kind FROM " + db.schema()
                + ".patient_document_deletions x WHERE x.patient_id=? AND x.state<>'COMPLETED' AND ("
                + overlap + ") ORDER BY (x.target_kind=?) DESC,x.accepted_at,x.id LIMIT 1", patient, consultation,
                document))
            {
                s.setObject(1, patient);
                int parameter = 2;
                if (target != Target.PATIENT)
                {
                    s.setObject(parameter++, consultation);
                    s.setObject(parameter++, target == Target.CONSULTATION ? consultation : document);
                }
                s.setString(parameter, target.name());
                try (var r = s.executeQuery())
                {
                    if (!r.next())
                    {
                        return null;
                    }
                    if (Target.valueOf(r.getString(2)) != target)
                    {
                        throw new PatientDocumentFailure("DOCUMENT_DELETION_PENDING", 409);
                    }
                    return status(patient, r.getObject(1, UUID.class));
                }
            }
        });
    }

    /** Selected document and its current row fingerprint.
     * @param consultationId optional owning consultation
     * @param fingerprint current row fingerprint
     */
    public record SelectedFile(UUID consultationId, byte[] fingerprint)
    {
    }

    public SelectedFile selectedFile(UUID patient, UUID document)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT d.consultation_id,"
                + "pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.to_jsonb(d)::text,'UTF8')) FROM "
                + db.schema() + ".patient_documents d WHERE d.patient_id=? AND d.id=?", patient, document))
            {
                s.setObject(1, patient);
                s.setObject(2, document);
                try (var r = s.executeQuery())
                {
                    if (!r.next())
                    {
                        throw new PatientDocumentFailure("DOCUMENT_NOT_FOUND", 404);
                    }
                    return new SelectedFile(r.getObject(1, UUID.class), r.getBytes(2));
                }
            }
        });
    }

    public long count(UUID patient, UUID consultation)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT count(*) FROM " + db.schema()
                + ".patient_documents WHERE patient_id=?" + (consultation == null ? "" : " AND consultation_id=?"),
                patient, consultation))
            {
                s.setObject(1, patient);
                if (consultation != null)
                {
                    s.setObject(2, consultation);
                }
                try (var r = s.executeQuery())
                {
                    r.next();
                    return r.getLong(1);
                }
            }
        });
    }

    public PatientDocumentDeletionStatus accept(UUID patient, Target target, UUID targetId, UUID actor, String role,
        byte[] fingerprint)
    {
        UUID id = UUID.randomUUID();
        db.execute(c ->
        {
            try (var s = c.prepareStatement("INSERT INTO " + db.schema() + ".patient_document_deletions"
                + " (id,target_kind,patient_id,consultation_id,document_id,accepted_by,accepted_role,"
                + "impact_fingerprint) VALUES (?,?,?,?,?,?,?,?)", id, patient, targetId, actor))
            {
                Object[] values = {id, target.name(), patient, target == Target.CONSULTATION ? targetId : null,
                    target == Target.DOCUMENT ? targetId : null, actor, role, fingerprint};
                for (int i = 0; i < values.length; i++)
                {
                    s.setObject(i + 1, values[i]);
                }
                s.executeUpdate();
            }
            try (var s = c.prepareStatement("SELECT " + db.schema() + ".patient_document_mark_deleting(?)", id))
            {
                s.setObject(1, id);
                s.execute();
            }
            attempts.cancelForTarget(id);
            return null;
        });
        return status(patient, id);
    }

    PatientDocumentDeletionStatus status(UUID patient, UUID id)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT x.target_kind,x.consultation_id,x.state,x.failure_category,"
                + "(SELECT count(*) FROM " + db.schema() + ".patient_document_target_ids(x.id)) FROM "
                + db.schema() + ".patient_document_deletions x WHERE x.id=? AND x.patient_id=?", id, patient))
            {
                s.setObject(1, id);
                s.setObject(2, patient);
                try (var r = s.executeQuery())
                {
                    if (!r.next())
                    {
                        throw new PatientDocumentFailure("DELETION_OPERATION_NOT_FOUND", 404);
                    }
                    UUID consultation = r.getObject(2, UUID.class);
                    return new PatientDocumentDeletionStatus(id, patient, consultation, Target.valueOf(r.getString(1)),
                        r.getString(3), r.getLong(5), r.getString(4), "/api/patients/" + patient
                            + "/deletion-operations/" + id);
                }
            }
        });
    }

    UUID claim(UUID operation, UUID owner, Provider provider)
    {
        UUID claim = UUID.randomUUID();
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("UPDATE " + db.schema() + ".patient_document_deletions"
                + " SET state='CLEANING',claim_id=?,claimed_until=now()+interval '2 minutes',failure_category=NULL"
                + " WHERE id=? AND state<>'COMPLETED' AND (claim_id IS NULL OR claimed_until<now())"
                + " AND (retry_at IS NULL OR retry_at<=now()) AND id IN (SELECT operation_id FROM "
                + db.schema() + "." + DUE_FUNCTION + "(?,?))", operation, owner))
            {
                s.setObject(1, claim);
                s.setObject(2, operation);
                s.setObject(3, owner);
                s.setString(4, provider.name());
                return s.executeUpdate() == 1 ? claim : null;
            }
        });
    }

    boolean owns(UUID operation, UUID claim)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT id FROM " + db.schema() + ".patient_document_deletions"
                + " WHERE id=? AND claim_id=? AND state='CLEANING' FOR UPDATE", operation))
            {
                s.setObject(1, operation);
                s.setObject(2, claim);
                try (var r = s.executeQuery())
                {
                    return r.next();
                }
            }
        });
    }

    boolean ownsTarget(UUID operation, UUID claim, UUID document)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT x.id FROM " + db.schema() + ".patient_document_deletions x"
                + " WHERE x.id=? AND x.claim_id=? AND x.state='CLEANING' AND ? IN (SELECT t.id FROM "
                + db.schema() + ".patient_document_target_ids(x.id) t(id)) FOR UPDATE OF x", operation, document))
            {
                s.setObject(1, operation);
                s.setObject(2, claim);
                s.setObject(3, document);
                try (var r = s.executeQuery())
                {
                    return r.next();
                }
            }
        });
    }

    boolean ready(PatientDocumentDeletionStatus operation)
    {
        return db.execute(c ->
        {
            String schema = db.schema();
            String sql = "SELECT EXISTS (SELECT 1 FROM " + schema + ".patient_document_deletions x"
                + " WHERE x.id=? AND x.patient_id=? AND x.target_kind=? AND x.state='CLEANING' AND NOT EXISTS"
                + " (SELECT 1 FROM " + schema + ".patient_document_target_ids(x.id) t(id) JOIN "
                + schema + ".patient_documents d ON d.id=t.id WHERE d.storage_state<>'DELETING' OR NOT "
                + schema + ".patient_document_erasure_ready(d.id)))";
            try (var s = c.prepareStatement(sql, operation.id(), operation.patientId()))
            {
                s.setObject(1, operation.id());
                s.setObject(2, operation.patientId());
                s.setString(3, operation.targetKind().name());
                try (var r = s.executeQuery())
                {
                    r.next();
                    return r.getBoolean(1);
                }
            }
        });
    }

    void removeTargets(PatientDocumentDeletionStatus operation)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + db.schema() + ".patient_document_remove_targets(?,?)",
                operation.id(), operation.patientId()))
            {
                s.setObject(1, operation.id());
                s.setObject(2, TenantContext.requireCabinetId());
                try (var r = s.executeQuery())
                {
                    r.next();
                    if (!r.getBoolean(1))
                    {
                        throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
                    }
                }
            }
            return null;
        });
    }

    void remove(UUID document, UUID operation)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + db.schema() + ".patient_document_remove(?,?)",
                document, operation))
            {
                s.setObject(1, document);
                s.setObject(2, operation);
                try (var r = s.executeQuery())
                {
                    r.next();
                    if (!r.getBoolean(1))
                    {
                        throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
                    }
                }
            }
            return null;
        });
    }

    boolean defer(UUID operation, UUID claim)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("UPDATE " + db.schema() + ".patient_document_deletions"
                + " SET state='PENDING',claim_id=NULL,claimed_until=NULL,failure_category=NULL,"
                + "retry_at=now()+interval '30 seconds' WHERE id=? AND claim_id=? AND state='CLEANING'", operation))
            {
                s.setObject(1, operation);
                s.setObject(2, claim);
                return s.executeUpdate() == 1;
            }
        });
    }

    boolean failed(UUID operation, UUID claim)
    {
        return updateState(operation, claim, false);
    }

    boolean complete(UUID operation, UUID claim)
    {
        return updateState(operation, claim, true);
    }

    private boolean updateState(UUID operation, UUID claim, boolean completed)
    {
        return db.execute(c ->
        {
            String set = completed
                ? "state='COMPLETED',completed_at=now(),failure_category=NULL,retry_at=NULL"
                : "state='FAILED',failure_category='CLEANUP_UNAVAILABLE',retry_at=now()+interval '30 seconds'";
            try (var s = c.prepareStatement("UPDATE " + db.schema() + ".patient_document_deletions SET " + set
                + ",claim_id=NULL,claimed_until=NULL WHERE id=? AND claim_id=? AND state='CLEANING'", operation))
            {
                s.setObject(1, operation);
                s.setObject(2, claim);
                return s.executeUpdate() == 1;
            }
        });
    }

    void completeChildren(UUID patient)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("UPDATE " + db.schema() + ".patient_document_deletions"
                + " SET state='COMPLETED',completed_at=now(),claim_id=NULL,claimed_until=NULL,"
                + "failure_category=NULL,retry_at=NULL WHERE patient_id=? AND target_kind='CONSULTATION'"
                + " AND state<>'COMPLETED'", patient))
            {
                s.setObject(1, patient);
                s.executeUpdate();
            }
            return null;
        });
    }

    void retry(UUID operation)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("UPDATE " + db.schema() + ".patient_document_deletions"
                + " SET retry_at=NULL WHERE id=? AND claim_id IS NULL AND state IN ('PENDING','FAILED')", operation))
            {
                s.setObject(1, operation);
                s.executeUpdate();
            }
            return null;
        });
    }

    List<PatientDocumentDeletionStatus> due(UUID owner, Provider provider)
    {
        return db.execute(c ->
        {
            String sql = "SELECT operation_id,patient_id FROM " + db.schema()
                + "." + DUE_FUNCTION + "(?,?)";
            List<PatientDocumentDeletionStatus> result = new ArrayList<>();
            try (var s = c.prepareStatement(sql, owner))
            {
                s.setObject(1, owner);
                s.setString(2, provider.name());
                try (var r = s.executeQuery())
                {
                    while (r.next())
                    {
                        result.add(status(r.getObject(2, UUID.class), r.getObject(1, UUID.class)));
                    }
                }
            }
            return result;
        });
    }

    void audit(UUID operation, String type, UUID entity, String action)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("INSERT INTO " + db.schema() + ".audit_logs"
                + " (id,cabinet_id,entity_type,entity_id,operation,user_id,user_role,timestamp)"
                + " SELECT ?,?, ?,?, ?,accepted_by,accepted_role,now() FROM " + db.schema()
                + ".patient_document_deletions WHERE id=?", entity, operation))
            {
                s.setObject(1, UUID.randomUUID());
                s.setObject(2, com.docukore.tenant.TenantContext.requireCabinetId());
                s.setString(3, type);
                s.setObject(4, entity);
                s.setString(5, action);
                s.setObject(6, operation);
                s.executeUpdate();
            }
            return null;
        });
    }
}

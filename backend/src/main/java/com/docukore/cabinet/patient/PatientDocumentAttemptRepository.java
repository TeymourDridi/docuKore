package com.docukore.cabinet.patient;

import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Candidate;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Provider;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.ProviderCall;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Tenant-scoped attempt journal. All methods run inside short metadata transactions. */
@Repository
class PatientDocumentAttemptRepository
{
    /** Stable projection; the physical namespace never changes on a retry. */
    private static final String COLUMNS = "id,document_id,owner_id,instance_id,storage_provider,storage_key,"
        + "writer_state,provider_phase,cancelled,multipart_upload_id,part_number,scratch_clean,erased,"
        + "single_dispatch,reserved_by,settlement_recovery";
    /** These phases have a journal entry but no proof of a response or non-dispatch. */
    private static final String UNPROVEN = "storage_provider='S3'"
        + " AND provider_phase IN ('CREATING','TRANSFERRING','COMPLETING')";
    /** Tenant-scoped SQL boundary. */
    private final PatientDocumentPersistence db;

    PatientDocumentAttemptRepository(PatientDocumentPersistence db)
    {
        this.db = db;
    }

    private String table()
    {
        return db.schema() + ".patient_document_upload_attempts";
    }

    void insert(UUID document, Candidate candidate, UUID actor)
    {
        change("INSERT INTO " + table() + " (id,document_id,owner_id,instance_id,storage_provider,storage_key,"
            + "reserved_by,single_dispatch,writer_state,provider_phase) VALUES (?,?,?,?,?,?,?,true,'RESERVED','IDLE')",
            candidate.attemptId(), document, candidate.ownerId(), candidate.instanceId(), candidate.provider().name(),
            candidate.key(), actor);
    }

    PatientDocumentUploadAttempt find(UUID id)
    {
        var rows = query("id=?", id);
        if (rows.isEmpty())
        {
            throw new PatientDocumentFailure("DOCUMENT_UPLOAD_NOT_FOUND", 404);
        }
        return rows.getFirst();
    }

    PatientDocumentUploadAttempt reservation(UUID document, UUID actor)
    {
        var rows = query("document_id=? AND reserved_by=? AND single_dispatch AND writer_state='RESERVED'"
            + " AND NOT cancelled AND reserve_until>now() ORDER BY created_at,id LIMIT 1", document, actor);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    boolean activate(UUID id, UUID instance)
    {
        return change("UPDATE " + table() + " SET writer_state='ACTIVE',writer_instance_id=?,updated_at=now(),"
            + "recover_after=now() WHERE id=? AND writer_state='RESERVED' AND NOT cancelled AND reserve_until>now()"
            + " AND single_dispatch AND reserved_by IS NOT NULL",
            instance, id) == 1;
    }

    boolean settle(UUID id)
    {
        return update(id, "writer_state='SETTLED'", "writer_state='ACTIVE' AND NOT cancelled"
            + " AND provider_phase IN ('IDLE','COMPLETED')");
    }

    /**
     * Records settlement of a cancelled writer under its guard once no provider call is outstanding.
     * This includes an UNCERTAIN writer whose exact provider call has since been acknowledged.
     *
     * @param id upload attempt identifier
     * @return true if the attempt met the settlement conditions and its row was updated
     */
    boolean settleCancelled(UUID id)
    {
        return update(id, "writer_state='SETTLED'", "cancelled AND NOT erased AND single_dispatch"
            + " AND reserved_by IS NOT NULL AND writer_state IN ('RESERVED','ACTIVE','UNCERTAIN','SETTLED')"
            + " AND provider_phase IN ('IDLE','COMPLETED','CREATE_NOT_SENT','PART_NOT_SENT','COMPLETE_NOT_SENT')");
    }

    boolean uncertain(UUID id)
    {
        return update(id, "writer_state='UNCERTAIN',settlement_recovery=CASE WHEN " + UNPROVEN
            + " THEN 'RETRY_1M' ELSE 'UNTRIED' END,recover_after=CASE WHEN " + UNPROVEN
            + " THEN now()+interval '1 minute' ELSE now() END",
            "writer_state='ACTIVE' AND settlement_recovery='UNTRIED'");
    }

    void cancel(UUID id)
    {
        update(id, "cancelled=true,recover_after=CASE WHEN settlement_recovery='UNTRIED' THEN now()"
            + " ELSE recover_after END", "NOT cancelled");
    }

    boolean cancelAbandoned(UUID id)
    {
        return update(id, "cancelled=true", "NOT erased AND single_dispatch AND reserved_by IS NOT NULL"
            + " AND (cancelled OR writer_state<>'RESERVED' OR reserve_until<=now())");
    }

    void cancelForTarget(UUID patient, UUID consultation)
    {
        String sql = "UPDATE " + table() + " a SET cancelled=true,recover_after=CASE WHEN settlement_recovery='UNTRIED'"
            + " THEN now() ELSE recover_after END,updated_at=now() FROM " + db.schema()
            + ".patient_documents d WHERE a.document_id=d.id AND d.patient_id=? AND NOT a.cancelled";
        if (consultation == null)
        {
            change(sql, patient);
        } else
        {
            change(sql + " AND d.consultation_id=?", patient, consultation);
        }
    }

    boolean scratchClean(UUID id)
    {
        return update(id, "scratch_clean=true", "writer_state='SETTLED'");
    }

    boolean erased(UUID id)
    {
        return update(id, "erased=true,scratch_clean=true,provider_phase='IDLE',part_number=NULL",
            "cancelled AND writer_state='SETTLED' AND provider_phase IN ('COMPLETED','IDLE',"
                + "'CREATE_NOT_SENT','PART_NOT_SENT','COMPLETE_NOT_SENT')");
    }

    void forget(UUID id)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + db.schema() + ".patient_document_remove_attempt(?)", id))
            {
                s.setObject(1, id);
                try (var r = s.executeQuery())
                {
                    if (!r.next() || !r.getBoolean(1))
                    {
                        throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
                    }
                }
            }
            return null;
        });
    }

    void beforeCall(UUID id, ProviderCall call)
    {
        // The immutable attempt has exactly one create. Parts and completion belong to that returned upload ID.
        if (change("UPDATE " + table() + " SET provider_phase=?,part_number=?,updated_at=now() WHERE id=?"
            + " AND NOT cancelled AND NOT erased AND writer_state='ACTIVE' AND provider_phase='IDLE'"
            + " AND multipart_upload_id IS NOT DISTINCT FROM ?", journalPhase(call), call.partNumber(), id,
            call.uploadId()) != 1)
        {
            throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
        }
    }

    void acknowledge(UUID id, ProviderCall call, String returnedHandle)
    {
        finishCall(id, call, "COMPLETE".equals(call.phase()) ? "COMPLETED" : "IDLE", returnedHandle);
    }

    void notSent(UUID id, ProviderCall call)
    {
        String phase = switch (call.phase())
        {
            case "CREATE" -> "CREATE_NOT_SENT";
            case "UPLOAD_PART" -> "PART_NOT_SENT";
            case "COMPLETE" -> "COMPLETE_NOT_SENT";
            default -> throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
        };
        finishCall(id, call, phase, null);
    }

    private void finishCall(UUID id, ProviderCall call, String phase, String returnedHandle)
    {
        // Exact phase, multipart session and part: never clear a different write or authorize another dispatch.
        if (change("UPDATE " + table() + " SET provider_phase=?,part_number=NULL,settlement_recovery='UNTRIED',"
            + "multipart_upload_id=COALESCE(?,multipart_upload_id),updated_at=now() WHERE id=? AND NOT erased"
            + " AND provider_phase=? AND multipart_upload_id IS NOT DISTINCT FROM ? AND part_number IS NOT DISTINCT"
            + " FROM ?", phase, returnedHandle, id, journalPhase(call), call.uploadId(), call.partNumber()) != 1)
        {
            throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
        }
    }

    private static String journalPhase(ProviderCall call)
    {
        return switch (call.phase())
        {
            case "CREATE" -> "CREATING";
            case "UPLOAD_PART" -> "TRANSFERRING";
            case "COMPLETE" -> "COMPLETING";
            default -> throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
        };
    }

    List<PatientDocumentUploadAttempt> due(UUID owner, Provider provider)
    {
        // This timestamp only claims a probe. It never certifies that the physical writer stopped.
        return db.execute(c ->
        {
            String sql = "WITH batch AS (SELECT a.id FROM " + table() + " a JOIN " + db.schema()
                + ".patient_documents d ON d.id=a.document_id WHERE a.owner_id=? AND a.storage_provider=?"
                + " AND NOT a.erased AND a.settlement_recovery<>'NEEDS_MANUAL_REVIEW'"
                + " AND a.single_dispatch AND a.reserved_by IS NOT NULL AND d.storage_state<>'DELETING'"
                + " AND a.recover_after<=now() AND (a.writer_state<>'SETTLED'"
                + " OR NOT a.scratch_clean OR a.cancelled) ORDER BY a.recover_after,a.id LIMIT 20"
                + " FOR UPDATE OF a SKIP LOCKED) UPDATE " + table() + " a SET recover_after=now()+interval '30 seconds'"
                + " WHERE a.id IN (SELECT id FROM batch) RETURNING " + COLUMNS;
            try (var s = c.prepareStatement(sql, owner))
            {
                s.setObject(1, owner);
                s.setString(2, provider.name());
                return rows(s);
            }
        });
    }

    List<PatientDocumentUploadAttempt> target(PatientDocumentDeletionStatus operation, UUID owner, Provider provider)
    {
        String where = "owner_id=? AND storage_provider=? AND NOT erased AND single_dispatch"
            + " AND reserved_by IS NOT NULL AND settlement_recovery<>'NEEDS_MANUAL_REVIEW'"
            + " AND (recover_after<=now() OR (settlement_recovery='UNTRIED' AND EXISTS (SELECT 1 FROM "
            + db.schema() + ".patient_document_deletions WHERE id=?"
            + " AND retry_at IS NULL))) AND document_id IN (SELECT id FROM " + db.schema()
            + ".patient_documents WHERE storage_state='DELETING' AND patient_id=?";
        String order = ") ORDER BY updated_at,id LIMIT 20";
        return operation.consultationId() == null
            ? query(where + order, owner, provider.name(), operation.id(), operation.patientId())
            : query(where + " AND consultation_id=?" + order, owner, provider.name(), operation.id(),
                operation.patientId(), operation.consultationId());
    }

    boolean deferUnproven(PatientDocumentUploadAttempt row)
    {
        var call = row.call();
        if (call == null || row.candidate().provider() != Provider.S3)
        {
            throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
        }
        String next;
        String deadline;
        switch (row.settlementRecovery())
        {
            case "UNTRIED" ->
            {
                next = "RETRY_1M";
                deadline = "now()+interval '1 minute'";
            }
            case "RETRY_1M" ->
            {
                next = "RETRY_15M";
                deadline = "now()+interval '15 minutes'";
            }
            case "RETRY_15M" ->
            {
                next = "RETRY_OVERNIGHT";
                deadline = "(date_trunc('day',now() AT TIME ZONE 'UTC')+interval '1 day 2 hours') AT TIME ZONE 'UTC'";
            }
            case "RETRY_OVERNIGHT" ->
            {
                next = "NEEDS_MANUAL_REVIEW";
                deadline = "recover_after";
            }
            default ->
            {
                return false;
            }
        }
        // Compare-and-set the exact observed call AND step. Two workers cannot spend the same retry twice.
        int changed = change("UPDATE " + table() + " SET settlement_recovery=?,updated_at=now(),recover_after="
            + deadline + " WHERE id=? AND owner_id=? AND storage_provider='S3' AND cancelled AND NOT erased"
            + " AND single_dispatch AND reserved_by IS NOT NULL AND settlement_recovery=? AND provider_phase=?"
            + " AND multipart_upload_id IS NOT DISTINCT FROM ? AND part_number IS NOT DISTINCT FROM ?", next, row.id(),
            row.candidate().ownerId(), row.settlementRecovery(), journalPhase(call), call.uploadId(),
            call.partNumber());
        return changed == 1 && "NEEDS_MANUAL_REVIEW".equals(next);
    }

    void inspected(UUID id)
    {
        update(id, "recover_after=now()+interval '30 seconds'", "NOT erased AND settlement_recovery='UNTRIED'");
    }

    private List<PatientDocumentUploadAttempt> query(String where, Object... parameters)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + COLUMNS + " FROM " + table() + " WHERE " + where,
                ids(parameters)))
            {
                bind(s, parameters);
                return rows(s);
            }
        });
    }

    private static List<PatientDocumentUploadAttempt> rows(PreparedStatement statement) throws SQLException
    {
        List<PatientDocumentUploadAttempt> result = new ArrayList<>();
        try (var r = statement.executeQuery())
        {
            while (r.next())
            {
                result.add(stored(r));
            }
        }
        return result;
    }

    private static PatientDocumentUploadAttempt stored(ResultSet r) throws SQLException
    {
        UUID id = r.getObject("id", UUID.class);
        var candidate = new Candidate(Provider.valueOf(r.getString("storage_provider")), r.getString("storage_key"),
            id, r.getObject("owner_id", UUID.class), r.getObject("instance_id", UUID.class));
        String phase = r.getString("provider_phase");
        String handle = r.getString("multipart_upload_id");
        Integer part = r.getObject("part_number", Integer.class);
        ProviderCall call = switch (phase)
        {
            case "IDLE", "COMPLETED", "CREATE_NOT_SENT", "PART_NOT_SENT", "COMPLETE_NOT_SENT" -> null;
            case "CREATING" -> new ProviderCall("CREATE", handle, part);
            case "TRANSFERRING" -> new ProviderCall("UPLOAD_PART", handle, part);
            case "COMPLETING" -> new ProviderCall("COMPLETE", handle, part);
            // Never reinterpret an unfamiliar journal entry as permission to erase.
            default -> new ProviderCall("UNKNOWN", handle, part);
        };
        return new PatientDocumentUploadAttempt(id, r.getObject("document_id", UUID.class), candidate,
            r.getObject("reserved_by", UUID.class), r.getString("writer_state"), call, r.getBoolean("cancelled"),
            r.getBoolean("scratch_clean"), r.getBoolean("erased"), r.getBoolean("single_dispatch"),
            r.getString("settlement_recovery"));
    }

    /**
     * Checks whether a writer could still modify a document targeted for deletion.
     * A failed erase is retryable only when every writer in the target is accounted for.
     *
     * @param operation deletion operation identifying the patient or consultation to check
     * @return true if a primary journal entry is missing or an unerased attempt cannot be confirmed settled
     */
    boolean hasUnsettledWriter(PatientDocumentDeletionStatus operation)
    {
        UUID consultation = operation.consultationId();
        String sql = "SELECT EXISTS (SELECT 1 FROM " + db.schema() + ".patient_documents d WHERE d.patient_id=?"
            + (consultation == null ? "" : " AND d.consultation_id=?")
            + " AND (NOT EXISTS (SELECT 1 FROM " + table() + " p WHERE p.document_id=d.id"
            + " AND p.storage_provider=d.storage_provider AND p.storage_key=d.storage_key)"
            + " OR EXISTS (SELECT 1 FROM " + table() + " a WHERE a.document_id=d.id AND NOT a.erased"
            + " AND (a.single_dispatch AND a.reserved_by IS NOT NULL AND a.owner_id IS NOT NULL"
            + " AND a.storage_key LIKE ('%/' || a.id::text) AND a.cancelled AND a.writer_state='SETTLED'"
            + " AND a.provider_phase IN ('IDLE','COMPLETED','CREATE_NOT_SENT','PART_NOT_SENT','COMPLETE_NOT_SENT'))"
            + " IS NOT TRUE)))";
        return db.execute(c ->
        {
            try (var s = c.prepareStatement(sql, operation.patientId(), consultation))
            {
                s.setObject(1, operation.patientId());
                if (consultation != null)
                {
                    s.setObject(2, consultation);
                }
                try (var rows = s.executeQuery())
                {
                    rows.next();
                    return rows.getBoolean(1);
                }
            }
        });
    }

    private boolean update(UUID id, String set, String where)
    {
        return change("UPDATE " + table() + " SET " + set + ",updated_at=now() WHERE id=? AND " + where, id) == 1;
    }

    private int change(String sql, Object... args)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement(sql, ids(args)))
            {
                bind(s, args);
                return s.executeUpdate();
            }
        });
    }

    // Only journal business/owner UUIDs have this Java type. Keys, multipart handles and provider data are strings.
    private static UUID[] ids(Object[] args)
    {
        return java.util.Arrays.stream(args).filter(UUID.class::isInstance).toArray(UUID[]::new);
    }

    private static void bind(PreparedStatement s, Object[] args) throws SQLException
    {
        for (int i = 0; i < args.length; i++)
        {
            s.setObject(i + 1, args[i]);
        }
    }
}

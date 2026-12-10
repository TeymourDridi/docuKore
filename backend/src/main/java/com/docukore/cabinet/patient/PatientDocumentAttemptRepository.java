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
        + "single_dispatch,reserved_by";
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
            + " AND provider_phase IN ('IDLE','COMPLETED')");
    }

    void uncertain(UUID id)
    {
        update(id, "writer_state='UNCERTAIN',recover_after=now()", "writer_state='ACTIVE'");
    }

    void cancel(UUID id)
    {
        update(id, "cancelled=true,recover_after=now()", "NOT cancelled");
    }

    boolean cancelAbandoned(UUID id)
    {
        return update(id, "cancelled=true", "NOT erased AND single_dispatch AND reserved_by IS NOT NULL"
            + " AND (cancelled OR writer_state<>'RESERVED' OR reserve_until<=now())");
    }

    void cancelForTarget(UUID patient, UUID consultation)
    {
        String sql = "UPDATE " + table() + " a SET cancelled=true,recover_after=now(),updated_at=now() FROM "
            + db.schema() + ".patient_documents d WHERE a.document_id=d.id AND d.patient_id=?";
        if (consultation == null)
        {
            change(sql, patient);
        } else
        {
            change(sql + " AND d.consultation_id=?", patient, consultation);
        }
    }

    void scratchClean(UUID id)
    {
        update(id, "scratch_clean=true", "writer_state='SETTLED'");
    }

    boolean erased(UUID id)
    {
        return update(id, "erased=true,scratch_clean=true,provider_phase='IDLE',part_number=NULL",
            "cancelled AND writer_state='SETTLED' AND provider_phase IN ('COMPLETED','IDLE')");
    }

    void forget(UUID id)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + db.schema() + ".patient_document_remove_attempt(?)"))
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
        // A writer's normal response or recovery's positive evidence must match the *same* outstanding call.
        if (change("UPDATE " + table() + " SET provider_phase=?,part_number=NULL,"
            + "multipart_upload_id=COALESCE(?,multipart_upload_id),updated_at=now() WHERE id=? AND NOT erased"
            + " AND provider_phase=? AND multipart_upload_id IS NOT DISTINCT FROM ? AND part_number IS NOT DISTINCT"
            + " FROM ?", "COMPLETE".equals(call.phase()) ? "COMPLETED" : "IDLE", returnedHandle, id,
            journalPhase(call), call.uploadId(), call.partNumber()) != 1)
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

    List<PatientDocumentUploadAttempt> due(UUID owner)
    {
        // This timestamp only schedules a probe. It never certifies that the physical writer stopped.
        return db.execute(c ->
        {
            String sql = "WITH batch AS (SELECT a.id FROM " + table() + " a JOIN " + db.schema()
                + ".patient_documents d ON d.id=a.document_id WHERE a.owner_id=? AND NOT a.erased"
                + " AND a.single_dispatch AND a.reserved_by IS NOT NULL AND d.storage_state<>'DELETING'"
                + " AND a.recover_after<=now() AND (a.writer_state<>'SETTLED'"
                + " OR NOT a.scratch_clean OR a.cancelled) ORDER BY a.recover_after,a.id LIMIT 20"
                + " FOR UPDATE OF a SKIP LOCKED) UPDATE " + table() + " a SET recover_after=now()+interval '30 seconds'"
                + " WHERE a.id IN (SELECT id FROM batch) RETURNING " + COLUMNS;
            try (var s = c.prepareStatement(sql))
            {
                s.setObject(1, owner);
                return rows(s);
            }
        });
    }

    List<PatientDocumentUploadAttempt> target(PatientDocumentDeletionStatus operation, UUID owner)
    {
        String where = "owner_id=? AND NOT erased AND single_dispatch AND reserved_by IS NOT NULL"
            + " AND document_id IN (SELECT id FROM " + db.schema()
            + ".patient_documents WHERE storage_state='DELETING' AND patient_id=?";
        // Oldest inspection first; a busy or ambiguous writer must not starve newer work.
        String order = ") ORDER BY updated_at,id LIMIT 20";
        return operation.consultationId() == null ? query(where + order, owner, operation.patientId())
            : query(where + " AND consultation_id=?" + order, owner, operation.patientId(), operation.consultationId());
    }

    void inspected(UUID id)
    {
        update(id, "recover_after=now()+interval '30 seconds'", "NOT erased");
    }

    private List<PatientDocumentUploadAttempt> query(String where, Object... parameters)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + COLUMNS + " FROM " + table() + " WHERE " + where))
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
            case "IDLE", "COMPLETED" -> null;
            case "CREATING" -> new ProviderCall("CREATE", handle, part);
            case "TRANSFERRING" -> new ProviderCall("UPLOAD_PART", handle, part);
            case "COMPLETING" -> new ProviderCall("COMPLETE", handle, part);
            // Never reinterpret an unfamiliar journal entry as permission to erase.
            default -> new ProviderCall("UNKNOWN", handle, part);
        };
        return new PatientDocumentUploadAttempt(id, r.getObject("document_id", UUID.class), candidate,
            r.getObject("reserved_by", UUID.class), r.getString("writer_state"), call, r.getBoolean("cancelled"),
            r.getBoolean("scratch_clean"), r.getBoolean("erased"), r.getBoolean("single_dispatch"));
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
            + " AND a.provider_phase IN ('IDLE','COMPLETED')) IS NOT TRUE)))";
        return db.execute(c ->
        {
            try (var s = c.prepareStatement(sql))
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
            try (var s = c.prepareStatement(sql))
            {
                bind(s, args);
                return s.executeUpdate();
            }
        });
    }

    private static void bind(PreparedStatement s, Object[] args) throws SQLException
    {
        for (int i = 0; i < args.length; i++)
        {
            s.setObject(i + 1, args[i]);
        }
    }
}

package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Candidate;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Provider;
import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Receipt;
import com.docukore.cabinet.patient.document.PatientDocumentService.Category;
import com.docukore.cabinet.patient.PatientNotFound;
import com.docukore.tenant.TenantContext;

import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Tenant metadata and exact immutable receipts; SQL identifiers derive exclusively from trusted context. */
@Repository
class PatientDocumentRepository
{
    /** Fixed statements in the current authorized tenant transaction. */
    private final PatientDocumentPersistence db;

    PatientDocumentRepository(PatientDocumentPersistence db)
    {
        this.db = db;
    }

    void requireWritable(UUID patientId, UUID consultationId)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT archived_at FROM " + db.schema()
                + ".patients WHERE id = ? AND cabinet_id = ?", patientId))
            {
                s.setObject(1, patientId);
                s.setObject(2, TenantContext.requireCabinetId());
                try (var r = s.executeQuery())
                {
                    if (!r.next())
                    {
                        throw new PatientNotFound();
                    }
                    if (r.getObject(1) != null)
                    {
                        throw new PatientDocumentFailure("PATIENT_ARCHIVED", 409);
                    }
                }
            }
            return null;
        });
        requireAssociation(patientId, consultationId);
    }

    void requireAssociation(UUID patientId, UUID consultationId)
    {
        boolean found = db.execute(c ->
        {
            String sql = consultationId == null
                ? "SELECT EXISTS (SELECT 1 FROM " + db.schema() + ".patients WHERE id=? AND cabinet_id=?)"
                : "SELECT EXISTS (SELECT 1 FROM " + db.schema()
                    + ".consultations c JOIN " + db.schema() + ".patients p ON p.id=c.patient_id"
                    + " WHERE p.id=? AND p.cabinet_id=? AND c.id=?)";
            try (var s = c.prepareStatement(sql, patientId, consultationId))
            {
                s.setObject(1, patientId);
                s.setObject(2, TenantContext.requireCabinetId());
                if (consultationId != null)
                {
                    s.setObject(3, consultationId);
                }
                try (var r = s.executeQuery())
                {
                    r.next();
                    return r.getBoolean(1);
                }
            }
        });
        if (!found)
        {
            throw new PatientDocumentFailure("DOCUMENT_NOT_FOUND", 404);
        }
    }

    Stored find(UUID patientId, UUID documentId)
    {
        Stored found = findBy("patient_id=? AND id=?", patientId, documentId);
        if (found == null)
        {
            throw new PatientDocumentFailure("DOCUMENT_NOT_FOUND", 404);
        }
        return found;
    }

    UUID patient(UUID documentId)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT patient_id FROM " + db.schema()
                + ".patient_documents WHERE id=?", documentId))
            {
                s.setObject(1, documentId);
                try (var r = s.executeQuery())
                {
                    if (!r.next())
                    {
                        throw new PatientDocumentFailure("DOCUMENT_UPLOAD_NOT_FOUND", 404);
                    }
                    return r.getObject(1, UUID.class);
                }
            }
        });
    }

    Stored request(UUID requestId)
    {
        return findBy("upload_request_id=?", requestId);
    }

    private Stored findBy(String filter, UUID... ids)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT * FROM " + db.schema() + ".patient_documents WHERE " + filter, ids))
            {
                for (int i = 0; i < ids.length; i++)
                {
                    s.setObject(i + 1, ids[i]);
                }
                try (var r = s.executeQuery())
                {
                    return r.next() ? stored(r) : null;
                }
            }
        });
    }

    Stored insert(UUID id, UUID patientId, UUID consultationId, UUID request, String filename, String mime,
                  Long declaredSize, String category, UUID actor, Candidate candidate)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("INSERT INTO " + db.schema() + ".patient_documents"
                + " (id,patient_id,consultation_id,upload_request_id,original_filename,declared_media_type,"
                + "declared_size_bytes,category,uploaded_by,storage_provider,storage_key,storage_state)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,'UPLOADING') ON CONFLICT (upload_request_id) DO NOTHING",
                id, patientId, consultationId, request, actor))
            {
                Object[] values = {id, patientId, consultationId, request, filename, mime, declaredSize, category,
                    actor, candidate.provider().name(), candidate.key()};
                for (int i = 0; i < values.length; i++)
                {
                    s.setObject(i + 1, values[i]);
                }
                s.executeUpdate();
            }
            return null;
        });
        var inserted = request(request);
        if (inserted == null || !id.equals(inserted.id()))
        {
            // Another patient's concurrent request may have won the tenant-unique key while this parent was locked.
            throw new PatientDocumentFailure("DOCUMENT_REPLAY_CONFLICT", 409);
        }
        return inserted;
    }

    boolean candidate(UUID id, String state, String type, Long size, String digest, Receipt receipt, String failure)
    {
        return db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + db.schema()
                + ".patient_document_candidate(?,?,?,?,?,?,NULL,?)", id))
            {
                Object[] values = {id, state, type, size, digest, receipt == null ? null : receipt.version(), failure};
                for (int i = 0; i < values.length; i++)
                {
                    s.setObject(i + 1, values[i]);
                }
                try (var r = s.executeQuery())
                {
                    r.next();
                    return r.getBoolean(1);
                }
            }
        });
    }

    void discard(UUID id)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("SELECT " + db.schema() + ".patient_document_discard_candidate(?)", id))
            {
                s.setObject(1, id);
                s.execute();
            }
            return null;
        });
    }

    PatientDocumentPageResponse page(UUID patientId, UUID consultationId, String scope, boolean inactive,
        Category category, Category excludedCategory, int page, int size)
    {
        String filter = " WHERE patient_id=? AND storage_state='AVAILABLE' AND deactivated_at IS "
            + (inactive ? "NOT NULL" : "NULL")
            + ("general".equals(scope) ? " AND consultation_id IS NULL" : "")
            + ("consultation".equals(scope) ? " AND consultation_id IS NOT NULL" : "")
            + (consultationId == null ? "" : " AND consultation_id=?")
            + (category == null ? "" : " AND category=?")
            + (excludedCategory == null ? "" : " AND category<>?");
        return db.execute(c ->
        {
            long total;
            try (var s = c.prepareStatement("SELECT count(*) FROM " + db.schema() + ".patient_documents" + filter,
                patientId, consultationId))
            {
                bindPageFilters(s, patientId, consultationId, category, excludedCategory);
                try (var r = s.executeQuery())
                {
                    r.next();
                    total = r.getLong(1);
                }
            }
            List<PatientDocumentResponse> items = new ArrayList<>();
            try (var s = c.prepareStatement("SELECT * FROM " + db.schema() + ".patient_documents" + filter
                + " ORDER BY uploaded_at DESC,id DESC LIMIT ? OFFSET ?", patientId, consultationId))
            {
                int index = bindPageFilters(s, patientId, consultationId, category, excludedCategory);
                s.setInt(index++, size);
                s.setLong(index, (long) page * size);
                try (var r = s.executeQuery())
                {
                    while (r.next())
                    {
                        items.add(stored(r).response());
                    }
                }
            }
            return new PatientDocumentPageResponse(List.copyOf(items), page, size, total, (total + size - 1) / size);
        });
    }

    private static int bindPageFilters(PreparedStatement statement, UUID patientId, UUID consultationId,
        Category category, Category excludedCategory) throws SQLException
    {
        int index = 1;
        statement.setObject(index++, patientId);
        if (consultationId != null)
        {
            statement.setObject(index++, consultationId);
        }
        if (category != null)
        {
            statement.setString(index++, category.name());
        }
        if (excludedCategory != null)
        {
            statement.setString(index++, excludedCategory.name());
        }
        return index;
    }

    void patch(UUID id, String category, Boolean active, UUID actor)
    {
        db.execute(c ->
        {
            try (var s = c.prepareStatement("UPDATE " + db.schema() + ".patient_documents SET "
                + "category=COALESCE(?,category),deactivated_at=CASE WHEN CAST(? AS boolean) IS NULL"
                + " THEN deactivated_at WHEN ? THEN NULL ELSE COALESCE(deactivated_at,now()) END,"
                + "deactivated_by=CASE WHEN CAST(? AS boolean) IS NULL THEN deactivated_by"
                + " WHEN ? THEN NULL ELSE ? END,"
                + "updated_at=now(),updated_by=? WHERE id=? AND storage_state='AVAILABLE'", actor, id))
            {
                Object[] values = {category, active, active, active, active, actor, actor, id};
                for (int i = 0; i < values.length; i++)
                {
                    s.setObject(i + 1, values[i]);
                }
                if (s.executeUpdate() != 1)
                {
                    throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
                }
            }
            return null;
        });
    }

    List<Stored> pendingCandidates()
    {
        return db.execute(c ->
        {
            List<Stored> result = new ArrayList<>();
            try (var s = c.prepareStatement("SELECT * FROM " + db.schema() + ".patient_documents"
                + " WHERE storage_state IN ('UPLOADING','FAILED') ORDER BY created_at LIMIT 20");
                 var r = s.executeQuery())
            {
                while (r.next())
                {
                    result.add(stored(r));
                }
            }
            return result;
        });
    }

    static Stored stored(ResultSet r) throws SQLException
    {
        return new Stored(r.getObject("id", UUID.class), r.getObject("patient_id", UUID.class),
            r.getObject("consultation_id", UUID.class), r.getString("original_filename"),
            r.getString("declared_media_type"), (Long) r.getObject("declared_size_bytes"), r.getString("media_type"),
            (Long) r.getObject("file_size_bytes"), r.getString("sha256"), r.getString("category"),
            r.getObject("uploaded_at", OffsetDateTime.class).toInstant(), r.getObject("uploaded_by", UUID.class),
            r.getObject("deactivated_at") == null, r.getString("storage_state"),
            new Receipt(Provider.valueOf(r.getString("storage_provider")), r.getString("storage_key"),
                r.getString("storage_version")));
    }

    record Stored(UUID id, UUID patientId, UUID consultationId, String filename, String declaredType,
                  Long declaredSize, String mediaType, Long size, String sha256, String category,
                  java.time.Instant uploadedAt, UUID uploadedBy, boolean active, String state, Receipt receipt)
    {
        Candidate candidate()
        {
            return new Candidate(receipt.provider(), receipt.key());
        }

        PatientDocumentResponse response()
        {
            return new PatientDocumentResponse(id, patientId, consultationId, filename, mediaType,
                size == null ? 0 : size, sha256, uploadedAt, uploadedBy, category, active);
        }

        void requireNotDeleting()
        {
            if ("DELETING".equals(state))
            {
                throw new PatientDocumentFailure("DOCUMENT_DELETION_PENDING", 409);
            }
        }

        void requireAvailable()
        {
            requireNotDeleting();
            if (!"AVAILABLE".equals(state))
            {
                throw new PatientDocumentFailure("DOCUMENT_CONFLICT", 409);
            }
        }
    }
}

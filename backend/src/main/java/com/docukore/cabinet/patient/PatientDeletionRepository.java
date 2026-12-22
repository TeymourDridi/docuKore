package com.docukore.cabinet.patient;

import com.docukore.cabinet.patient.medical.StoredMedicalAlert;
import com.docukore.cabinet.patient.document.PatientDocumentPersistence;
import com.docukore.tenant.TenantContext;
import com.docukore.tenant.TenantPersistenceGuard;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Fixed deletion queries using the connection already enlisted in the trusted tenant transaction. */
@Repository
public class PatientDeletionRepository
{
    /** Fixed statements share the protected document/deletion JDBC failure boundary. */
    private final PatientDocumentPersistence db;

    public PatientDeletionRepository(PatientDocumentPersistence db)
    {
        this.db = db;
    }

    Snapshot snapshot(UUID patientId)
    {
        String sql = """
            SELECT consultations, allergies, conditions, medical_alerts, documents, document_bytes,
                incomplete_uploads, fingerprint
            FROM %s.patient_document_deletion_impact(?, ?)
            """.formatted(schema());
        return db.executeDeletion(connection ->
        {
            try (var statement = connection.prepareStatement(sql, patientId))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, patientId);
                try (var rows = statement.executeQuery())
                {
                    if (!rows.next())
                    {
                        throw new PatientNotFound();
                    }
                    return new Snapshot(rows.getLong(1), rows.getLong(2), rows.getLong(3),
                        rows.getLong(4), rows.getLong(5), rows.getLong(6), rows.getLong(7), rows.getBytes(8));
                }
            }
        });
    }

    /**
     * Checks the tenant's appointment history after the deletion transaction locks the patient FOR UPDATE.
     *
     * @param patientId the trusted patient identifier already scoped by the deletion transaction
     * @return whether appointment history is present
     */
    public boolean hasAppointmentHistory(UUID patientId)
    {
        return db.executeDeletion(connection ->
        {
            // Older tenant schemas have no agenda. Inspect the catalog, never runtime Flyway history.
            try (var relation = connection.prepareStatement("SELECT pg_catalog.to_regclass(?) IS NOT NULL", patientId))
            {
                relation.setString(1, schema() + ".appointments");
                try (var rows = relation.executeQuery())
                {
                    rows.next();
                    if (!rows.getBoolean(1))
                    {
                        return false;
                    }
                }
            }
            try (var statement = connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM " + schema()
                + ".appointments AS appointment JOIN " + schema() + ".patients AS patient"
                + " ON patient.id = appointment.patient_id WHERE patient.cabinet_id = ? AND patient.id = ?)",
                patientId))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, patientId);
                try (var rows = statement.executeQuery())
                {
                    rows.next();
                    return rows.getBoolean(1);
                }
            }
        });
    }

    public void deletePatient(UUID patientId)
    {
        String sql = "DELETE FROM %s.patients WHERE cabinet_id = ? AND id = ?".formatted(schema());
        int deleted = db.executeDeletion(connection ->
        {
            try (var statement = connection.prepareStatement(sql, patientId))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, patientId);
                return statement.executeUpdate();
            }
        });
        if (deleted != 1)
        {
            throw new PatientNotFound();
        }
    }

    public List<UUID> deleteClinicalRecords(UUID patientId, ClinicalRecord record, UUID childId)
    {
        String schema = schema();
        String sql = """
            DELETE FROM %s.%s AS child USING %s.patients AS patient
            WHERE patient.cabinet_id = ? AND patient.id = ? AND child.patient_id = patient.id%s
            RETURNING child.id
            """.formatted(schema, record.table, schema, childId == null ? "" : " AND child.id = ?");
        return db.executeDeletion(connection ->
        {
            try (var statement = connection.prepareStatement(sql, patientId, childId))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, patientId);
                if (childId != null)
                {
                    statement.setObject(3, childId);
                }
                try (var rows = statement.executeQuery())
                {
                    List<UUID> deleted = new ArrayList<>();
                    while (rows.next())
                    {
                        deleted.add(rows.getObject(1, UUID.class));
                    }
                    return deleted;
                }
            }
        });
    }

    List<StoredMedicalAlert> alerts(UUID patientId)
    {
        String schema = schema();
        String sql = """
            SELECT alert.id, alert.alert_description, alert.is_active, alert.created_at
            FROM %s.patient_medical_alerts AS alert
            JOIN %s.patients AS patient ON patient.id = alert.patient_id
            WHERE patient.cabinet_id = ? AND patient.id = ?
            ORDER BY alert.created_at DESC, alert.id DESC
            """.formatted(schema, schema);
        return db.executeDeletion(connection ->
        {
            try (var statement = connection.prepareStatement(sql, patientId))
            {
                statement.setObject(1, TenantContext.requireCabinetId());
                statement.setObject(2, patientId);
                try (var rows = statement.executeQuery())
                {
                    List<StoredMedicalAlert> alerts = new ArrayList<>();
                    while (rows.next())
                    {
                        alerts.add(new StoredMedicalAlert(rows.getObject(1, UUID.class), rows.getString(2),
                            rows.getBoolean(3), rows.getObject(4, OffsetDateTime.class).toInstant()));
                    }
                    return alerts;
                }
            }
        });
    }

    private static String schema()
    {
        return TenantPersistenceGuard.quotedSchema();
    }

    /** Fixed clinical tables and audit categories. None is selected by request data. */
    public enum ClinicalRecord
    {
        /** A recorded patient consultation. */
        CONSULTATION("consultations", "consultation"),
        /** A saved patient allergy, including inactive history. */
        ALLERGY("patient_allergies", "patient_allergy"),
        /** A saved chronic condition, including inactive history. */
        CONDITION("patient_conditions", "patient_condition"),
        /** An existing stored medical alert. */
        MEDICAL_ALERT("patient_medical_alerts", "patient_medical_alert");

        /** Trusted table identifier. */
        private final String table;
        /** Allowlisted audit category. */
        private final String auditType;

        ClinicalRecord(String table, String auditType)
        {
            this.table = table;
            this.auditType = auditType;
        }

        public String auditType()
        {
            return auditType;
        }
    }

    /**
     * Consistent database snapshot, never serialized as an API response.
     *
     * @param consultations consultation count
     * @param allergies allergy count
     * @param conditions chronic condition count
     * @param medicalAlerts stored medical alert count
     * @param documents completed original count, including inactive originals
     * @param documentBytes total known original bytes
     * @param incompleteUploads interrupted or pending uploads
     * @param fingerprint deterministic digest of the chart and all existing patient-owned tables
     */
    record Snapshot(long consultations, long allergies, long conditions, long medicalAlerts,
                    long documents, long documentBytes, long incompleteUploads, byte[] fingerprint)
    {
    }
}

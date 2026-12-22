package com.docukore.cabinet.consultation;

import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/** A recorded encounter in the patient's tenant schema, distinct from a scheduled appointment. */
@Entity
@Table(name = "consultations")
public class Consultation
{
    /** Application-generated consultation UUID. */
    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    /** Patient UUID, scoped by the tenant foreign key. */
    @Column(name = "patient_id", nullable = false, updatable = false)
    private UUID patientId;

    /** Actual time of the encounter, not the time of entry. */
    @Column(name = "consultation_date", nullable = false)
    private Instant consultationDate;

    /** Optional consultation note, separate from the patient's initial note. */
    @Column(name = "note", columnDefinition = "text")
    private String note;

    /** Time the consultation was first recorded. */
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Last record modification time, initially the creation time. */
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Optional clinical details stored alongside the encounter. */
    @Embedded
    private ConsultationClinicalFields clinicalFields;

    /** Required by JPA field access. */
    protected Consultation()
    {
    }

    Consultation(UUID patientId, Instant consultationDate, String note, Instant recordedAt,
                 ConsultationClinicalFields clinicalFields)
    {
        this.id = UUID.randomUUID();
        this.patientId = patientId;
        this.consultationDate = consultationDate;
        this.note = note;
        this.createdAt = recordedAt;
        this.updatedAt = recordedAt;
        this.clinicalFields = clinicalFields;
    }

    UUID id()
    {
        return id;
    }

    ConsultationResponse toResponse()
    {
        return new ConsultationResponse(id, patientId, consultationDate, note, createdAt, updatedAt, clinicalFields);
    }

    void update(Instant consultationDate, String note, Instant updatedAt, ConsultationClinicalFields clinicalFields)
    {
        this.consultationDate = consultationDate;
        this.note = note;
        this.updatedAt = updatedAt;
        this.clinicalFields = clinicalFields;
    }
}

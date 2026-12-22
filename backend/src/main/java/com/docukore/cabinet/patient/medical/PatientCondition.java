package com.docukore.cabinet.patient.medical;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/** A recorded chronic condition in the patient's tenant schema. */
@Entity
@Table(name = "patient_conditions")
public class PatientCondition
{
    /** Application-generated identity. */
    @Id
    @Column(name = "id", updatable = false)
    private UUID id;
    /** Owning patient. */
    @Column(name = "patient_id", nullable = false, updatable = false)
    private UUID patientId;
    /** Recorded or reused condition name. */
    @Column(name = "condition_name", nullable = false)
    private String conditionName;
    /** Optional short note. */
    @Column(name = "note")
    private String note;
    /** Current activity status; inactive rows preserve history. */
    @Column(name = "is_active", nullable = false)
    private boolean active;
    /** Server-controlled recording time. */
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    /** Server-controlled time of the last effective edit. */
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    /** Authenticated recording actor. */
    @Column(name = "created_by", nullable = false, updatable = false)
    private UUID createdBy;

    protected PatientCondition()
    {
    }

    PatientCondition(UUID patientId, String name, String note, UUID actor, Instant now)
    {
        this.id = UUID.randomUUID();
        this.patientId = patientId;
        this.createdBy = actor;
        this.createdAt = now;
        update(name, note, true, now);
    }

    void update(String name, String note, boolean active, Instant now)
    {
        this.conditionName = name;
        this.note = note;
        this.active = active;
        this.updatedAt = now;
    }

    PatientConditionResponse toResponse()
    {
        return new PatientConditionResponse(id, patientId, conditionName, note, active, createdAt, updatedAt);
    }
}

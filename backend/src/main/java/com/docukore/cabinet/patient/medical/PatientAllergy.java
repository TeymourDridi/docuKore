package com.docukore.cabinet.patient.medical;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** An allergy in the existing V3 tenant table, independent of individual consultations. */
@Entity
@Table(name = "patient_allergies")
public class PatientAllergy
{
    /** Application-generated identity. */
    @Id
    @Column(name = "id", updatable = false)
    private UUID id;
    /** Owning patient. */
    @Column(name = "patient_id", nullable = false, updatable = false)
    private UUID patientId;
    /** Existing V3 allergen category. */
    @Enumerated(EnumType.STRING)
    @Column(name = "allergen_type", nullable = false)
    private AllergenType allergenType;
    /** Recorded or reused allergen name. */
    @Column(name = "allergen_name", nullable = false)
    private String allergenName;
    /** Severity of the recorded reaction, which may be unknown. */
    @Enumerated(EnumType.STRING)
    @Column(name = "reaction_severity", nullable = false)
    private ReactionSeverity reactionSeverity;
    /** Optional reaction text. */
    @Column(name = "reaction_description")
    private String reactionDescription;
    /** Optional date without time or zone. */
    @Column(name = "onset_date")
    private LocalDate onsetDate;
    /** Legacy activity may be null; only true denotes active. */
    @Column(name = "is_active")
    private Boolean active;
    /** Optional additional notes. */
    @Column(name = "notes")
    private String notes;
    /** Verification is never written by these workflows. */
    @Column(name = "verified_by", insertable = false, updatable = false)
    private UUID verifiedBy;
    /** Verification time, if present in the existing record. */
    @Column(name = "verified_at", insertable = false, updatable = false)
    private Instant verifiedAt;
    /** Server-controlled recording time. */
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    /** Server-controlled time of the last effective edit. */
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    /** Authenticated recording actor. */
    @Column(name = "created_by", updatable = false)
    private UUID createdBy;

    protected PatientAllergy()
    {
    }

    PatientAllergy(UUID patientId, Details details, UUID actor, Instant now)
    {
        this.id = UUID.randomUUID();
        this.patientId = patientId;
        this.createdBy = actor;
        this.createdAt = now;
        update(details, now);
    }

    Details details()
    {
        return new Details(allergenType, allergenName, reactionSeverity, reactionDescription, onsetDate, active, notes);
    }

    void update(Details details, Instant now)
    {
        this.allergenType = details.type();
        this.allergenName = details.name();
        this.reactionSeverity = details.severity();
        this.reactionDescription = details.description();
        this.onsetDate = details.onsetDate();
        this.active = details.active();
        this.notes = details.notes();
        this.updatedAt = now;
    }

    PatientAllergyResponse toResponse()
    {
        return new PatientAllergyResponse(id, patientId, allergenType, allergenName, reactionSeverity,
            reactionDescription, onsetDate, Boolean.TRUE.equals(active), notes, verifiedBy, verifiedAt,
            createdAt, updatedAt);
    }

    /**
     * Editable allergy values, compared independently of identity and provenance.
     *
     * @param type allergen category
     * @param name allergen name
     * @param severity reaction severity
     * @param description optional reaction text
     * @param onsetDate optional calendar date
     * @param active persisted activity state, including legacy null
     * @param notes optional additional notes
     */
    record Details(AllergenType type, String name, ReactionSeverity severity, String description, LocalDate onsetDate,
                   Boolean active, String notes)
    {
        @Override
        public String toString()
        {
            return "PatientAllergy.Details[redacted]";
        }
    }
}

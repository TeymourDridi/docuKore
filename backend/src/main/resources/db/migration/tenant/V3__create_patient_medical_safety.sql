-- Patient allergies, chronic conditions and medical alerts.

CREATE TABLE "${flyway:defaultSchema}".patient_allergies (
    id UUID CONSTRAINT patient_allergies_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    allergen_type VARCHAR(50) NOT NULL,
    allergen_name VARCHAR(255) NOT NULL,
    reaction_severity VARCHAR(50) NOT NULL,
    reaction_description TEXT,
    onset_date DATE,
    verified_by UUID,
    verified_at TIMESTAMPTZ,
    is_active BOOLEAN DEFAULT true,
    notes TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT patient_allergies_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT,
    CONSTRAINT valid_allergen_type CHECK (
        allergen_type IN ('DRUG', 'FOOD', 'ENVIRONMENTAL', 'OTHER')
    ),
    CONSTRAINT valid_reaction_severity CHECK (
        reaction_severity IN ('UNKNOWN', 'MILD', 'MODERATE', 'SEVERE', 'LIFE_THREATENING')
    )
);

COMMENT ON COLUMN "${flyway:defaultSchema}".patient_allergies.reaction_severity IS
    'UNKNOWN means a recorded allergy with unknown reaction severity, not no known allergies.';

CREATE INDEX idx_patient_allergies_patient_id
    ON "${flyway:defaultSchema}".patient_allergies (patient_id);
CREATE INDEX idx_patient_allergies_active
    ON "${flyway:defaultSchema}".patient_allergies (patient_id, is_active)
    WHERE is_active = true;
CREATE INDEX idx_patient_allergies_severity
    ON "${flyway:defaultSchema}".patient_allergies (patient_id, reaction_severity)
    WHERE is_active = true AND reaction_severity IN ('SEVERE', 'LIFE_THREATENING');

CREATE TABLE "${flyway:defaultSchema}".patient_medical_alerts (
    id UUID CONSTRAINT patient_medical_alerts_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    alert_type VARCHAR(50) NOT NULL,
    alert_code VARCHAR(100),
    alert_description TEXT NOT NULL,
    severity VARCHAR(50) NOT NULL,
    effective_from TIMESTAMPTZ NOT NULL,
    effective_until TIMESTAMPTZ,
    is_active BOOLEAN DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    CONSTRAINT patient_medical_alerts_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT,
    CONSTRAINT valid_alert_type CHECK (
        alert_type IN ('CONTRAINDICATION', 'PRECAUTION', 'INTERACTION_WARNING',
                       'PROCEDURE_RESTRICTION', 'INFECTIOUS', 'OTHER')
    ),
    CONSTRAINT valid_severity CHECK (
        severity IN ('INFO', 'WARNING', 'CRITICAL')
    )
);

CREATE INDEX idx_patient_medical_alerts_patient_id
    ON "${flyway:defaultSchema}".patient_medical_alerts (patient_id);
CREATE INDEX idx_patient_medical_alerts_active
    ON "${flyway:defaultSchema}".patient_medical_alerts (patient_id, is_active)
    WHERE is_active = true;
CREATE INDEX idx_patient_medical_alerts_critical
    ON "${flyway:defaultSchema}".patient_medical_alerts (patient_id, severity)
    WHERE is_active = true AND severity = 'CRITICAL';

CREATE TABLE "${flyway:defaultSchema}".patient_conditions (
    id UUID CONSTRAINT patient_conditions_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    condition_name VARCHAR(255) NOT NULL,
    note VARCHAR(500),
    is_active BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by UUID NOT NULL,
    CONSTRAINT patient_conditions_patient_fk FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT,
    CONSTRAINT patient_conditions_name_not_blank CHECK (condition_name ~ '[^[:space:]]')
);

CREATE INDEX idx_patient_conditions_patient_id
    ON "${flyway:defaultSchema}".patient_conditions (patient_id);

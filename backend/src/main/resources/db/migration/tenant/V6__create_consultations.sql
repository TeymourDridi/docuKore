-- Chronological patient consultations with optional structured clinical fields.

CREATE TABLE "${flyway:defaultSchema}".consultations (
    id UUID CONSTRAINT consultations_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    consultation_date TIMESTAMPTZ NOT NULL,
    note TEXT,
    motif TEXT,
    symptoms TEXT,
    medical_observations TEXT,
    clinical_examination TEXT,
    blood_pressure VARCHAR(32),
    heart_rate INTEGER,
    temperature_c NUMERIC(4,1),
    weight_kg NUMERIC(6,2),
    diagnosis TEXT,
    treatment TEXT,
    recommendations TEXT,
    follow_up TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT consultations_patient_fk FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT,
    CONSTRAINT consultations_id_patient_key UNIQUE (id, patient_id),
    CONSTRAINT consultations_heart_rate_check CHECK (heart_rate > 0),
    CONSTRAINT consultations_temperature_c_check CHECK (temperature_c BETWEEN -999.9 AND 999.9),
    CONSTRAINT consultations_weight_kg_check CHECK (weight_kg BETWEEN 0.01 AND 9999.99)
);

CREATE INDEX idx_consultations_patient_history
    ON "${flyway:defaultSchema}".consultations (patient_id, consultation_date DESC, id DESC);

-- Core patient identity, contact, address and emergency contact records.

CREATE TABLE "${flyway:defaultSchema}".patients (
    id UUID CONSTRAINT patients_pkey PRIMARY KEY,
    cabinet_id UUID NOT NULL,
    patient_number VARCHAR(50) NOT NULL,
    legal_given_name VARCHAR(255) NOT NULL,
    legal_family_name VARCHAR(255) NOT NULL,
    birth_year INTEGER,
    birth_month INTEGER,
    birth_day INTEGER,
    birth_precision VARCHAR(20) NOT NULL DEFAULT 'UNKNOWN',
    legacy_source_system_id UUID,
    legacy_record_id VARCHAR(255),
    import_batch_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_by UUID,
    initial_note TEXT,
    archived_at TIMESTAMPTZ,
    CONSTRAINT unique_patient_number UNIQUE (cabinet_id, patient_number),
    CONSTRAINT unique_legacy_source UNIQUE (legacy_source_system_id, legacy_record_id),
    CONSTRAINT valid_birth_precision CHECK (
        birth_precision IN ('COMPLETE_DATE', 'YEAR_MONTH', 'YEAR_ONLY', 'UNKNOWN')
    ),
    -- Deterministic calendar validation, including leap centuries. IS TRUE prevents
    -- SQL NULL from accepting incomplete precision. Future-date policy belongs in Java.
    CONSTRAINT valid_birth_date CHECK ((CASE birth_precision
        WHEN 'UNKNOWN' THEN birth_year IS NULL AND birth_month IS NULL AND birth_day IS NULL
        WHEN 'YEAR_ONLY' THEN birth_year > 0 AND birth_month IS NULL AND birth_day IS NULL
        WHEN 'YEAR_MONTH' THEN birth_year > 0 AND birth_month BETWEEN 1 AND 12 AND birth_day IS NULL
        WHEN 'COMPLETE_DATE' THEN birth_year > 0 AND birth_month BETWEEN 1 AND 12
            AND birth_day BETWEEN 1 AND CASE
                WHEN birth_month = 2 THEN CASE
                    WHEN birth_year % 400 = 0 OR (birth_year % 4 = 0 AND birth_year % 100 <> 0) THEN 29
                    ELSE 28 END
                WHEN birth_month IN (4, 6, 9, 11) THEN 30 ELSE 31 END
        ELSE false END) IS TRUE)
);

COMMENT ON COLUMN "${flyway:defaultSchema}".patients.archived_at IS
    'Soft archive marker; preserves safety records and does not release active phone assignments. Authorization and retention policy are application responsibilities.';

CREATE SEQUENCE "${flyway:defaultSchema}".patient_number_seq AS BIGINT START WITH 1 NO CYCLE;

CREATE INDEX idx_patients_cabinet_given_name
    ON "${flyway:defaultSchema}".patients (cabinet_id, legal_given_name);
CREATE INDEX idx_patients_cabinet_family_name
    ON "${flyway:defaultSchema}".patients (cabinet_id, legal_family_name);
CREATE INDEX idx_patients_created_at
    ON "${flyway:defaultSchema}".patients (created_at DESC);

CREATE TABLE "${flyway:defaultSchema}".patient_names (
    id UUID CONSTRAINT patient_names_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    name_type VARCHAR(50) NOT NULL,
    given_name VARCHAR(255) NOT NULL,
    family_name VARCHAR(255) NOT NULL,
    language_tag VARCHAR(35),
    script_code VARCHAR(4),
    notes TEXT,
    is_current BOOLEAN DEFAULT true,
    valid_from DATE,
    valid_until DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT patient_names_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE CASCADE,
    CONSTRAINT valid_name_type CHECK (
        name_type IN ('PREFERRED', 'FORMER', 'TRANSLITERATION', 'ALIAS')
    )
);

CREATE INDEX idx_patient_names_patient_id
    ON "${flyway:defaultSchema}".patient_names (patient_id);
CREATE INDEX idx_patient_names_current
    ON "${flyway:defaultSchema}".patient_names (patient_id, is_current)
    WHERE is_current = true;

CREATE TABLE "${flyway:defaultSchema}".patient_identifiers (
    id UUID CONSTRAINT patient_identifiers_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    identifier_type VARCHAR(50) NOT NULL,
    identifier_value VARCHAR(255) NOT NULL,
    issuing_country VARCHAR(3),
    issuing_authority VARCHAR(255),
    issue_date DATE,
    expiry_date DATE,
    validation_status VARCHAR(50) NOT NULL DEFAULT 'NOT_VERIFIED',
    verified_by UUID,
    verified_at TIMESTAMPTZ,
    verification_method VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT patient_identifiers_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE CASCADE,
    CONSTRAINT patient_identifiers_identity_key UNIQUE
        (patient_id, identifier_type, identifier_value, issuing_country),
    CONSTRAINT valid_identifier_type CHECK (
        identifier_type IN ('NATIONAL_ID', 'PASSPORT', 'DRIVER_LICENSE', 'TAX_ID',
                            'INSURANCE_ID', 'SOCIAL_SECURITY', 'MEDICAL_LICENSE', 'OTHER')
    ),
    CONSTRAINT valid_validation_status CHECK (
        validation_status IN ('NOT_VERIFIED', 'VERIFIED', 'EXPIRED', 'INVALID')
    )
);

CREATE INDEX idx_patient_identifiers_value
    ON "${flyway:defaultSchema}".patient_identifiers (identifier_type, identifier_value);

CREATE TABLE "${flyway:defaultSchema}".patient_administrative_identity (
    id UUID CONSTRAINT patient_administrative_identity_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    documented_gender VARCHAR(50) NOT NULL DEFAULT 'NOT_SPECIFIED',
    indicated_gender VARCHAR(50) NOT NULL DEFAULT 'NOT_SPECIFIED',
    pronouns VARCHAR(50),
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT patient_administrative_identity_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE CASCADE,
    CONSTRAINT patient_administrative_identity_patient_id_key UNIQUE (patient_id),
    CONSTRAINT valid_documented_gender CHECK (
        documented_gender IN ('MALE', 'FEMALE', 'OTHER', 'NOT_SPECIFIED')
    ),
    CONSTRAINT valid_indicated_gender CHECK (
        indicated_gender IN ('MALE', 'FEMALE', 'OTHER', 'NOT_SPECIFIED')
    )
);

CREATE TABLE "${flyway:defaultSchema}".patient_contacts (
    id UUID CONSTRAINT patient_contacts_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    contact_type VARCHAR(50) NOT NULL,
    value VARCHAR(255) NOT NULL,
    value_normalized VARCHAR(255),
    is_primary_for_type BOOLEAN DEFAULT false,
    preferred_for_communications BOOLEAN DEFAULT false,
    validation_status VARCHAR(50) NOT NULL DEFAULT 'NOT_VERIFIED',
    verified_at TIMESTAMPTZ,
    is_current BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT patient_contacts_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE CASCADE,
    CONSTRAINT valid_contact_type CHECK (
        contact_type IN ('PHONE', 'MOBILE', 'EMAIL', 'FAX', 'EMERGENCY_PHONE')
    ),
    CONSTRAINT valid_validation_status CHECK (
        validation_status IN ('NOT_VERIFIED', 'VERIFIED', 'INVALID')
    ),
    CONSTRAINT patient_contacts_active_phone_e164 CHECK (
        contact_type NOT IN ('PHONE', 'MOBILE') OR is_current = false OR
        (value_normalized IS NOT NULL AND value_normalized ~ '\A\+[1-9][0-9]{1,14}\Z')
    )
);

COMMENT ON CONSTRAINT patient_contacts_active_phone_e164 ON "${flyway:defaultSchema}".patient_contacts IS
    'E.164-shaped storage only, not country metadata validation. Application normalizes with TN as initial default and preserves original value. Manual patients need not have a phone.';

-- Partial unique index: only one current contact per type/value combination.
CREATE UNIQUE INDEX idx_patient_contacts_unique_current
    ON "${flyway:defaultSchema}".patient_contacts (patient_id, contact_type, value)
    WHERE is_current = true;

CREATE INDEX idx_patient_contacts_patient_id
    ON "${flyway:defaultSchema}".patient_contacts (patient_id);

CREATE UNIQUE INDEX idx_patient_contacts_unique_normalized_phone
    ON "${flyway:defaultSchema}".patient_contacts (value_normalized)
    WHERE contact_type IN ('PHONE', 'MOBILE') AND is_current = true AND value_normalized IS NOT NULL;

COMMENT ON INDEX "${flyway:defaultSchema}".idx_patient_contacts_unique_normalized_phone IS
    'Enforces unique normalized phone numbers per patient within cabinet. Phone numbers normalized to E.164 format with Tunisia (+216) default country. Application layer responsible for normalization using libphonenumber or equivalent.';

CREATE TABLE "${flyway:defaultSchema}".patient_addresses (
    id UUID CONSTRAINT patient_addresses_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    address_type VARCHAR(50) NOT NULL,
    street_address_line_1 VARCHAR(255) NOT NULL,
    street_address_line_2 VARCHAR(255),
    city VARCHAR(255) NOT NULL,
    postal_code VARCHAR(20),
    state_province VARCHAR(255),
    country VARCHAR(3),
    is_current BOOLEAN DEFAULT true,
    is_primary_for_type BOOLEAN DEFAULT false,
    valid_from DATE,
    valid_until DATE,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT patient_addresses_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE CASCADE,
    CONSTRAINT valid_address_type CHECK (
        address_type IN ('RESIDENTIAL', 'MAILING', 'WORK', 'EMERGENCY', 'OTHER')
    )
);

-- Partial unique index: only one primary address per type when current.
CREATE UNIQUE INDEX idx_patient_addresses_primary
    ON "${flyway:defaultSchema}".patient_addresses (patient_id, address_type)
    WHERE is_current = true AND is_primary_for_type = true;

CREATE INDEX idx_patient_addresses_patient_id
    ON "${flyway:defaultSchema}".patient_addresses (patient_id);

CREATE TABLE "${flyway:defaultSchema}".patient_emergency_contacts (
    id UUID CONSTRAINT patient_emergency_contacts_pkey PRIMARY KEY,
    patient_id UUID NOT NULL,
    relationship VARCHAR(50) NOT NULL,
    full_name VARCHAR(255) NOT NULL,
    phone_number VARCHAR(20),
    alternative_phone VARCHAR(20),
    email VARCHAR(255),
    address VARCHAR(510),
    is_primary_contact BOOLEAN DEFAULT false,
    notes TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT patient_emergency_contacts_patient_id_fkey FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE CASCADE,
    CONSTRAINT valid_relationship CHECK (
        relationship IN ('SPOUSE', 'PARENT', 'CHILD', 'SIBLING', 'RELATIVE',
                         'FRIEND', 'LEGAL_GUARDIAN', 'OTHER')
    )
);

CREATE INDEX idx_patient_emergency_contacts_patient_id
    ON "${flyway:defaultSchema}".patient_emergency_contacts (patient_id);

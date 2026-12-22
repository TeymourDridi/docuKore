-- Staff profiles scoped to the tenant cabinet.

CREATE TABLE "${flyway:defaultSchema}".staff_profiles (
    id UUID CONSTRAINT staff_profiles_pkey PRIMARY KEY,
    cabinet_id UUID NOT NULL,
    user_id UUID NOT NULL,
    staff_role VARCHAR(50) NOT NULL,
    professional_license_number VARCHAR(100),
    license_issuing_country VARCHAR(3),
    license_expiry_date DATE,
    specialization VARCHAR(255),
    professional_title VARCHAR(255),
    is_active BOOLEAN DEFAULT true,
    activated_at TIMESTAMPTZ,
    deactivated_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT staff_profiles_cabinet_user_key UNIQUE (cabinet_id, user_id),
    CONSTRAINT valid_staff_role CHECK (
        staff_role IN ('DOCTOR', 'SECRETARY', 'NURSE', 'TECHNICIAN', 'OTHER')
    )
);

CREATE INDEX idx_staff_profiles_user_id
    ON "${flyway:defaultSchema}".staff_profiles (user_id);
CREATE INDEX idx_staff_profiles_active
    ON "${flyway:defaultSchema}".staff_profiles (cabinet_id, is_active)
    WHERE is_active = true;

-- Global account identity shared across all cabinets.

CREATE TABLE "${flyway:defaultSchema}".users (
    id UUID CONSTRAINT users_pkey PRIMARY KEY,
    username VARCHAR(255) NOT NULL,
    username_normalized VARCHAR(255) NOT NULL,
    email VARCHAR(255),
    email_normalized VARCHAR(255),
    password_hash VARCHAR(255) NOT NULL,
    full_name VARCHAR(255),
    deployment_mode VARCHAR(50),
    created_at TIMESTAMPTZ NOT NULL,
    activated_at TIMESTAMPTZ,
    last_login_at TIMESTAMPTZ,
    account_status VARCHAR(50) NOT NULL DEFAULT 'PENDING_ACTIVATION',
    email_verified_at TIMESTAMPTZ,
    CONSTRAINT users_username_normalized_key UNIQUE (username_normalized),
    CONSTRAINT email_not_blank CHECK (email IS NULL OR email <> ''),
    CONSTRAINT valid_account_status CHECK (
        account_status IN ('PENDING_ACTIVATION', 'ACTIVE', 'LOCKED', 'SUSPENDED')
    ),
    CONSTRAINT valid_deployment_mode CHECK (
        deployment_mode IS NULL OR deployment_mode IN ('local', 'hosted')
    )
);

CREATE UNIQUE INDEX idx_users_email_normalized_unique
    ON "${flyway:defaultSchema}".users (email_normalized)
    WHERE email_normalized IS NOT NULL;
CREATE INDEX idx_users_username_normalized
    ON "${flyway:defaultSchema}".users (username_normalized);
CREATE INDEX idx_users_created_at
    ON "${flyway:defaultSchema}".users (created_at DESC);

CREATE TABLE "${flyway:defaultSchema}".installation_setup (
    id SMALLINT CONSTRAINT installation_setup_pkey PRIMARY KEY CHECK (id = 1),
    first_owner_id UUID,
    completed_at TIMESTAMPTZ,
    CONSTRAINT installation_setup_owner_fk FOREIGN KEY (first_owner_id)
        REFERENCES "${flyway:defaultSchema}".users (id) ON DELETE RESTRICT,
    CONSTRAINT installation_setup_owner_requires_completion
        CHECK (first_owner_id IS NULL OR completed_at IS NOT NULL)
);

INSERT INTO "${flyway:defaultSchema}".installation_setup (id, completed_at)
VALUES (1, NULL);

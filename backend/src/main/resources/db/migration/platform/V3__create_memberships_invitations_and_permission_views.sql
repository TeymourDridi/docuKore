-- Cabinet membership, granular permission history and staff invitations.

CREATE TABLE "${flyway:defaultSchema}".cabinet_memberships (
    id UUID CONSTRAINT cabinet_memberships_pkey PRIMARY KEY,
    cabinet_id UUID NOT NULL,
    user_id UUID NOT NULL,
    membership_role VARCHAR(50) NOT NULL,
    staff_type VARCHAR(50),
    status VARCHAR(50) NOT NULL,
    invited_at TIMESTAMPTZ,
    activated_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    CONSTRAINT cabinet_memberships_cabinet_fk FOREIGN KEY (cabinet_id)
        REFERENCES "${flyway:defaultSchema}".cabinets (id) ON DELETE CASCADE,
    CONSTRAINT cabinet_memberships_user_fk FOREIGN KEY (user_id)
        REFERENCES "${flyway:defaultSchema}".users (id) ON DELETE CASCADE,
    CONSTRAINT valid_membership_role CHECK (membership_role IN ('OWNER', 'MEMBER')),
    CONSTRAINT valid_staff_type CHECK (staff_type IS NULL OR staff_type IN ('DOCTOR', 'SECRETARY', 'SYSTEM')),
    CONSTRAINT valid_status CHECK (status IN ('ACTIVE', 'INACTIVE', 'PENDING_INVITATION')),
    CONSTRAINT unique_cabinet_user UNIQUE (cabinet_id, user_id)
);

CREATE INDEX idx_cabinet_memberships_cabinet_id
    ON "${flyway:defaultSchema}".cabinet_memberships (cabinet_id);
CREATE INDEX idx_cabinet_memberships_user_id
    ON "${flyway:defaultSchema}".cabinet_memberships (user_id);
CREATE INDEX idx_cabinet_memberships_status
    ON "${flyway:defaultSchema}".cabinet_memberships (status);
CREATE INDEX idx_cabinet_memberships_membership_role
    ON "${flyway:defaultSchema}".cabinet_memberships (membership_role);
CREATE INDEX idx_cabinet_memberships_cabinet_user_status
    ON "${flyway:defaultSchema}".cabinet_memberships (cabinet_id, user_id, status);
CREATE INDEX idx_cabinet_memberships_status_role
    ON "${flyway:defaultSchema}".cabinet_memberships (status, membership_role);
CREATE INDEX idx_cabinet_memberships_cabinet_status_active
    ON "${flyway:defaultSchema}".cabinet_memberships (cabinet_id, status)
    WHERE status = 'ACTIVE';

CREATE TABLE "${flyway:defaultSchema}".membership_permissions (
    id UUID CONSTRAINT membership_permissions_pkey PRIMARY KEY,
    membership_id UUID NOT NULL,
    permission_code VARCHAR(100) NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL,
    granted_by UUID,
    revoked_at TIMESTAMPTZ,
    CONSTRAINT membership_permissions_membership_fk FOREIGN KEY (membership_id)
        REFERENCES "${flyway:defaultSchema}".cabinet_memberships (id) ON DELETE CASCADE,
    CONSTRAINT membership_permissions_granted_by_fk FOREIGN KEY (granted_by)
        REFERENCES "${flyway:defaultSchema}".users (id) ON DELETE SET NULL
);

-- Only one active grant may exist for each membership and permission code.
CREATE UNIQUE INDEX idx_membership_permissions_active_unique
    ON "${flyway:defaultSchema}".membership_permissions (membership_id, permission_code)
    WHERE revoked_at IS NULL;
CREATE INDEX idx_membership_permissions_membership_id
    ON "${flyway:defaultSchema}".membership_permissions (membership_id);
CREATE INDEX idx_membership_permissions_permission_code
    ON "${flyway:defaultSchema}".membership_permissions (permission_code);
CREATE INDEX idx_membership_permissions_active_by_membership
    ON "${flyway:defaultSchema}".membership_permissions (membership_id)
    WHERE revoked_at IS NULL;

CREATE TABLE "${flyway:defaultSchema}".invitations (
    id UUID CONSTRAINT invitations_pkey PRIMARY KEY,
    cabinet_id UUID NOT NULL,
    invited_email_or_identifier VARCHAR(255) NOT NULL,
    token_hash VARCHAR(255) NOT NULL,
    staff_type VARCHAR(50) NOT NULL,
    initial_permission_template VARCHAR(100),
    status VARCHAR(50) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    accepted_at TIMESTAMPTZ,
    accepted_by UUID,
    rejected_at TIMESTAMPTZ,
    rejected_by UUID,
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT invitations_cabinet_fk FOREIGN KEY (cabinet_id)
        REFERENCES "${flyway:defaultSchema}".cabinets (id) ON DELETE CASCADE,
    CONSTRAINT invitations_token_hash_key UNIQUE (token_hash),
    CONSTRAINT invitations_created_by_fk FOREIGN KEY (created_by)
        REFERENCES "${flyway:defaultSchema}".users (id) ON DELETE RESTRICT,
    CONSTRAINT invitations_accepted_by_fk FOREIGN KEY (accepted_by)
        REFERENCES "${flyway:defaultSchema}".users (id) ON DELETE SET NULL,
    CONSTRAINT invitations_rejected_by_fk FOREIGN KEY (rejected_by)
        REFERENCES "${flyway:defaultSchema}".users (id) ON DELETE SET NULL,
    CONSTRAINT valid_staff_type CHECK (staff_type IN ('DOCTOR', 'SECRETARY', 'SYSTEM')),
    CONSTRAINT valid_invitation_status CHECK (
        status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'EXPIRED', 'REVOKED')
    )
);

CREATE INDEX idx_invitations_cabinet_id
    ON "${flyway:defaultSchema}".invitations (cabinet_id);
CREATE INDEX idx_invitations_status
    ON "${flyway:defaultSchema}".invitations (status);
CREATE INDEX idx_invitations_expires_at
    ON "${flyway:defaultSchema}".invitations (expires_at);
CREATE INDEX idx_invitations_accepted_by
    ON "${flyway:defaultSchema}".invitations (accepted_by)
    WHERE accepted_by IS NOT NULL;
CREATE INDEX idx_invitations_pending
    ON "${flyway:defaultSchema}".invitations (cabinet_id, status)
    WHERE status = 'PENDING';
CREATE INDEX idx_invitations_status_expires
    ON "${flyway:defaultSchema}".invitations (status, expires_at);
CREATE INDEX idx_invitations_cabinet_pending_expires
    ON "${flyway:defaultSchema}".invitations (cabinet_id, status, expires_at)
    WHERE status = 'PENDING';

-- Permission writes go through restricted views; the base table stays read-only to runtime.
CREATE VIEW "${flyway:defaultSchema}".record_deletion_permissions AS
    SELECT id, membership_id, permission_code, granted_at, granted_by, revoked_at
    FROM "${flyway:defaultSchema}".membership_permissions
    WHERE permission_code = 'DELETE_RECORDS'
    WITH LOCAL CHECK OPTION;

CREATE VIEW "${flyway:defaultSchema}".read_write_permissions AS
    SELECT id, membership_id, permission_code, granted_at, granted_by, revoked_at
    FROM "${flyway:defaultSchema}".membership_permissions
    WHERE permission_code = 'READ_WRITE'
    WITH LOCAL CHECK OPTION;

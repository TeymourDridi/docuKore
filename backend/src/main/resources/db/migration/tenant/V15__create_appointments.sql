-- V15: One cabinet agenda, elapsed-time bookings and append-only operational history.
DO $$
BEGIN
    IF NOT (
        (current_database() = 'docukore_test' AND current_user = 'docukore_test_runner')
        OR (current_database() = 'docukore' AND current_user = 'docukore_migrator')
    ) THEN
        RAISE EXCEPTION 'Invalid migration database and owner role';
    END IF;
    IF '${flyway:defaultSchema}' !~ '^[a-z][a-z0-9_]{0,62}$' THEN
        RAISE EXCEPTION 'Invalid tenant schema identifier';
    END IF;
END;
$$;

CREATE TABLE "${flyway:defaultSchema}".agenda_settings (
    id BOOLEAN PRIMARY KEY DEFAULT true,
    time_zone VARCHAR(255),
    initialized_by UUID,
    initialized_at TIMESTAMPTZ,
    CONSTRAINT agenda_settings_singleton CHECK (id),
    CONSTRAINT agenda_settings_initialization_valid CHECK (
        (time_zone IS NULL AND initialized_by IS NULL AND initialized_at IS NULL)
        OR (time_zone IS NOT NULL AND time_zone ~ '[^[:space:]]'
            AND initialized_by IS NOT NULL AND initialized_at IS NOT NULL AND isfinite(initialized_at))
    )
);

-- No inferred timezone. Only an owner-authorized backend path selects a supported IANA region.
INSERT INTO "${flyway:defaultSchema}".agenda_settings (id) VALUES (true);

CREATE TABLE "${flyway:defaultSchema}".appointments (
    id UUID PRIMARY KEY,
    patient_id UUID NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    duration_minutes INTEGER NOT NULL,
    status VARCHAR(32) NOT NULL,
    reason VARCHAR(255),
    notes VARCHAR(2000),
    cancellation_reason VARCHAR(255),
    version BIGINT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    updated_by UUID NOT NULL,
    CONSTRAINT appointments_patient_fk FOREIGN KEY (patient_id)
        REFERENCES "${flyway:defaultSchema}".patients (id) ON DELETE RESTRICT,
    CONSTRAINT appointments_duration_valid CHECK (
        duration_minutes BETWEEN 5 AND 240 AND duration_minutes % 5 = 0
    ),
    CONSTRAINT appointments_interval_valid CHECK (
        isfinite(starts_at) AND isfinite(ends_at) AND ends_at > starts_at
        AND ends_at = starts_at + duration_minutes * INTERVAL '1 minute'
    ),
    CONSTRAINT appointments_status_valid CHECK (
        status IN ('SCHEDULED', 'ARRIVED', 'IN_PROGRESS', 'COMPLETED', 'NO_SHOW', 'CANCELLED')
    ),
    CONSTRAINT appointments_version_valid CHECK (version >= 1),
    CONSTRAINT appointments_metadata_valid CHECK (
        isfinite(created_at) AND isfinite(updated_at) AND updated_at >= created_at
    ),
    CONSTRAINT appointments_cancellation_valid CHECK (cancellation_reason IS NULL OR status = 'CANCELLED'),
    -- A single range needs only PostgreSQL's built-in GiST range operator class, not btree_gist.
    CONSTRAINT appointments_no_overlap EXCLUDE USING gist (
        tstzrange(starts_at, ends_at, '[)') WITH &&
    ) WHERE (status <> 'CANCELLED')
);

CREATE INDEX idx_appointments_starts_at_id ON "${flyway:defaultSchema}".appointments (starts_at, id);
CREATE INDEX idx_appointments_patient_id ON "${flyway:defaultSchema}".appointments (patient_id);

CREATE TABLE "${flyway:defaultSchema}".appointment_events (
    id UUID PRIMARY KEY,
    appointment_id UUID NOT NULL,
    version BIGINT NOT NULL,
    event_kind VARCHAR(32) NOT NULL,
    actor_id UUID NOT NULL,
    actor_role VARCHAR(16) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    previous_starts_at TIMESTAMPTZ,
    previous_ends_at TIMESTAMPTZ,
    previous_status VARCHAR(32),
    new_starts_at TIMESTAMPTZ NOT NULL,
    new_ends_at TIMESTAMPTZ NOT NULL,
    new_status VARCHAR(32) NOT NULL,
    changed_fields TEXT[] NOT NULL,
    CONSTRAINT appointment_events_appointment_fk FOREIGN KEY (appointment_id)
        REFERENCES "${flyway:defaultSchema}".appointments (id) ON DELETE RESTRICT,
    -- The unique B-tree is also the FK/history ordering index; no duplicate index is needed.
    CONSTRAINT appointment_events_version_unique UNIQUE (appointment_id, version),
    CONSTRAINT appointment_events_version_valid CHECK (version >= 1),
    CONSTRAINT appointment_events_kind_valid CHECK (
        event_kind IN ('CREATED', 'EDITED', 'RESCHEDULED', 'STATUS_CHANGED')
    ),
    CONSTRAINT appointment_events_actor_role_valid CHECK (actor_role IN ('OWNER', 'MEMBER')),
    CONSTRAINT appointment_events_time_valid CHECK (isfinite(occurred_at)),
    CONSTRAINT appointment_events_previous_valid CHECK (
        (event_kind = 'CREATED' AND previous_starts_at IS NULL
            AND previous_ends_at IS NULL AND previous_status IS NULL)
        OR (event_kind <> 'CREATED' AND previous_starts_at IS NOT NULL
            AND previous_ends_at IS NOT NULL AND previous_status IS NOT NULL
            AND isfinite(previous_starts_at) AND isfinite(previous_ends_at)
            AND previous_ends_at > previous_starts_at
            AND previous_status IN ('SCHEDULED', 'ARRIVED', 'IN_PROGRESS', 'COMPLETED', 'NO_SHOW', 'CANCELLED'))
    ),
    CONSTRAINT appointment_events_new_valid CHECK (
        isfinite(new_starts_at) AND isfinite(new_ends_at) AND new_ends_at > new_starts_at
        AND new_status IN ('SCHEDULED', 'ARRIVED', 'IN_PROGRESS', 'COMPLETED', 'NO_SHOW', 'CANCELLED')
    ),
    CONSTRAINT appointment_events_changed_fields_valid CHECK (
        (cardinality(changed_fields) = 0 OR array_ndims(changed_fields) = 1)
        AND array_position(changed_fields, NULL) IS NULL
        AND changed_fields <@ ARRAY['starts_at', 'ends_at', 'duration_minutes', 'status',
            'reason', 'notes', 'cancellation_reason']::TEXT[]
    )
);

-- V8 defaults grant broad DML to future tables. Revoke first, then allow only exact runtime operations.
REVOKE ALL PRIVILEGES ON TABLE "${flyway:defaultSchema}".agenda_settings,
    "${flyway:defaultSchema}".appointments, "${flyway:defaultSchema}".appointment_events FROM PUBLIC, docukore_app;
GRANT SELECT ON TABLE "${flyway:defaultSchema}".agenda_settings TO docukore_app;
GRANT UPDATE (time_zone, initialized_by, initialized_at)
    ON TABLE "${flyway:defaultSchema}".agenda_settings TO docukore_app;
GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".appointments TO docukore_app;
GRANT UPDATE (starts_at, ends_at, duration_minutes, status, reason, notes, cancellation_reason,
    version, updated_at, updated_by) ON TABLE "${flyway:defaultSchema}".appointments TO docukore_app;
GRANT SELECT, INSERT ON TABLE "${flyway:defaultSchema}".appointment_events TO docukore_app;

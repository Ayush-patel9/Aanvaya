CREATE TABLE rollback_policies (
    project_id uuid NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    service_key varchar(63) NOT NULL,
    environment_key varchar(63) NOT NULL,
    enabled boolean NOT NULL DEFAULT false,
    max_error_rate double precision NOT NULL DEFAULT 0.05 CHECK (max_error_rate > 0 AND max_error_rate <= 1.0),
    max_p95_latency_ms double precision NOT NULL DEFAULT 500.0 CHECK (max_p95_latency_ms > 0),
    cooldown_minutes integer NOT NULL DEFAULT 15 CHECK (cooldown_minutes BETWEEN 1 AND 1440),
    webhook_url varchar(500),
    updated_by varchar(64),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, service_key, environment_key),
    FOREIGN KEY (project_id, service_key) REFERENCES services (project_id, key) ON DELETE CASCADE,
    FOREIGN KEY (project_id, environment_key) REFERENCES environments (project_id, key) ON DELETE CASCADE
);

CREATE TABLE rollback_events (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id uuid NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    deployment_id uuid NOT NULL REFERENCES deployments (id) ON DELETE CASCADE,
    target_deployment_id uuid REFERENCES deployments (id) ON DELETE SET NULL,
    service_key varchar(63) NOT NULL,
    environment_key varchar(63) NOT NULL,
    status varchar(32) NOT NULL CHECK (status IN (
        'TRIGGERED', 'WEBHOOK_SENT', 'WEBHOOK_FAILED', 'SKIPPED_COOLDOWN', 'SKIPPED_NO_BASELINE', 'HEALTHY'
    )),
    reason text NOT NULL,
    observed_error_rate double precision,
    observed_p95_latency_ms double precision,
    triggered_by varchar(64),
    triggered_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX rollback_events_target_idx
    ON rollback_events (project_id, service_key, environment_key, triggered_at DESC);

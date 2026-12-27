CREATE TABLE idempotency_keys (
    principal_key varchar(128) NOT NULL,
    http_method varchar(10) NOT NULL,
    request_path varchar(512) NOT NULL,
    idempotency_key varchar(128) NOT NULL,
    request_hash bytea NOT NULL CHECK (octet_length(request_hash) = 32),
    state varchar(16) NOT NULL CHECK (state IN ('IN_PROGRESS', 'COMPLETED')),
    response_status integer,
    response_content_type varchar(255),
    response_body bytea,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (principal_key, http_method, request_path, idempotency_key)
);

CREATE INDEX idempotency_keys_expires_idx ON idempotency_keys (expires_at);

CREATE TABLE background_jobs (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    job_type varchar(64) NOT NULL CHECK (job_type ~ '^[A-Z0-9_]+$'),
    deduplication_key varchar(128),
    payload jsonb NOT NULL DEFAULT '{}'::jsonb,
    status varchar(20) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'DEAD_LETTER')),
    priority integer NOT NULL DEFAULT 0,
    attempts integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL DEFAULT 3 CHECK (max_attempts BETWEEN 1 AND 20),
    next_run_at timestamptz NOT NULL DEFAULT now(),
    locked_by varchar(128),
    locked_until timestamptz,
    last_error text,
    result jsonb,
    created_by varchar(64),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz
);

CREATE UNIQUE INDEX background_jobs_dedup_active_idx
    ON background_jobs (job_type, deduplication_key)
    WHERE deduplication_key IS NOT NULL AND status IN ('PENDING', 'RUNNING');

CREATE INDEX background_jobs_poll_idx
    ON background_jobs (priority DESC, next_run_at ASC, created_at ASC)
    WHERE status IN ('PENDING', 'RUNNING');

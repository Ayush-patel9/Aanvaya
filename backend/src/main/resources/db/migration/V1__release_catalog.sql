CREATE TABLE projects (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    slug varchar(63) NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    name varchar(120) NOT NULL CHECK (length(btrim(name)) > 0),
    repository varchar(150) NOT NULL,
    ingestion_token_digest bytea NOT NULL CHECK (octet_length(ingestion_token_digest) = 32),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE services (
    project_id uuid NOT NULL REFERENCES projects (id),
    key varchar(63) NOT NULL CHECK (key ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    PRIMARY KEY (project_id, key)
);

CREATE TABLE environments (
    project_id uuid NOT NULL REFERENCES projects (id),
    key varchar(63) NOT NULL CHECK (key ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    PRIMARY KEY (project_id, key)
);

CREATE TABLE deployments (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    project_id uuid NOT NULL REFERENCES projects (id),
    service_key varchar(63) NOT NULL,
    environment_key varchar(63) NOT NULL,
    provider varchar(40) NOT NULL,
    external_deployment_id varchar(200) NOT NULL,
    version varchar(150) NOT NULL,
    commit_sha varchar(64) NOT NULL CHECK (commit_sha ~ '^([0-9a-f]{40}|[0-9a-f]{64})$'),
    deployed_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (project_id, service_key) REFERENCES services (project_id, key),
    FOREIGN KEY (project_id, environment_key) REFERENCES environments (project_id, key),
    CONSTRAINT deployments_rollout_identity
        UNIQUE (project_id, service_key, environment_key, provider, external_deployment_id)
);

CREATE INDEX deployments_project_history
    ON deployments (project_id, deployed_at DESC, id DESC);

CREATE INDEX deployments_target_history
    ON deployments (project_id, service_key, environment_key, deployed_at DESC, id DESC);

CREATE TABLE github_webhooks (
    project_id uuid PRIMARY KEY,
    service_key varchar(63) NOT NULL,
    repository_id bigint NOT NULL CHECK (repository_id > 0),
    secret_nonce uuid NOT NULL,
    FOREIGN KEY (project_id, service_key) REFERENCES services (project_id, key)
);

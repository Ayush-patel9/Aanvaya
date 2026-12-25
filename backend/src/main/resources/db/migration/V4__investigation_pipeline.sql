CREATE TABLE pipeline_runs (
    deployment_id uuid PRIMARY KEY REFERENCES deployments (id),
    baseline_deployment_id uuid REFERENCES deployments (id)
);

CREATE TABLE pipeline_evidence (
    deployment_id uuid NOT NULL REFERENCES pipeline_runs (deployment_id),
    kind text NOT NULL CHECK (kind IN ('telemetry', 'changes')),
    window_seconds integer NOT NULL CHECK (window_seconds BETWEEN 60 AND 3600),
    available_at timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 0,
    result jsonb,
    PRIMARY KEY (deployment_id, kind)
);

CREATE INDEX pipeline_evidence_due ON pipeline_evidence (kind, available_at, deployment_id)
    WHERE result IS NULL;

CREATE TABLE investigations (
    deployment_id uuid PRIMARY KEY REFERENCES pipeline_runs (deployment_id),
    report jsonb NOT NULL
);

ALTER TABLE pipeline_evidence DROP CONSTRAINT pipeline_evidence_kind_check;
ALTER TABLE pipeline_evidence ADD CONSTRAINT pipeline_evidence_kind_check
    CHECK (kind IN ('telemetry', 'changes', 'regression', 'rca', 'dependencies'));

INSERT INTO pipeline_evidence (deployment_id, kind, window_seconds, available_at)
SELECT e.deployment_id, 'dependencies', e.window_seconds, d.deployed_at + (e.window_seconds + 30) * interval '1 second'
FROM pipeline_evidence e
JOIN deployments d ON d.id = e.deployment_id
WHERE e.kind = 'telemetry'
  AND NOT EXISTS (SELECT 1 FROM investigations i WHERE i.deployment_id = e.deployment_id)
ON CONFLICT DO NOTHING;

CREATE TABLE investigation_evaluations (
    deployment_id uuid NOT NULL REFERENCES investigations(deployment_id),
    candidate_rank integer NOT NULL CHECK (candidate_rank >= 1),
    verdict text NOT NULL CHECK (verdict IN ('CONFIRMED', 'REJECTED', 'UNSURE')),
    note text NOT NULL CHECK (length(note) <= 2000),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (deployment_id, candidate_rank)
);

ALTER TABLE pipeline_evidence DROP CONSTRAINT pipeline_evidence_kind_check;
ALTER TABLE pipeline_evidence ADD CONSTRAINT pipeline_evidence_kind_check
    CHECK (kind IN ('telemetry', 'changes', 'regression', 'rca'));

INSERT INTO pipeline_evidence (deployment_id, kind, window_seconds)
SELECT e.deployment_id, 'rca', e.window_seconds
FROM pipeline_evidence e
WHERE e.kind = 'regression'
  AND NOT EXISTS (SELECT 1 FROM investigations i WHERE i.deployment_id = e.deployment_id)
ON CONFLICT (deployment_id, kind) DO NOTHING;

INSERT INTO pipeline_evidence (deployment_id, kind, window_seconds, available_at)
SELECT telemetry.deployment_id, 'regression', telemetry.window_seconds, telemetry.available_at
FROM pipeline_evidence telemetry
WHERE telemetry.kind = 'telemetry'
  AND NOT EXISTS (SELECT 1 FROM investigations i WHERE i.deployment_id = telemetry.deployment_id)
ON CONFLICT (deployment_id, kind) DO NOTHING;

UPDATE pipeline_evidence regression
SET result = NULL, attempts = 0, available_at = now()
WHERE regression.kind = 'regression'
  AND regression.result->>'status' = 'UNAVAILABLE'
  AND regression.result->>'reason' = 'Telemetry evidence is still pending'
  AND NOT EXISTS (SELECT 1 FROM investigations i WHERE i.deployment_id = regression.deployment_id);

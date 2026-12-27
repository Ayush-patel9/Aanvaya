package dev.releaselens.pipeline;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "investigation")
class InvestigationWorker {
    private final JdbcClient jdbc;

    InvestigationWorker(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void assemble() {
        jdbc.sql("""
                INSERT INTO investigations (deployment_id, report)
                SELECT r.deployment_id, jsonb_build_object(
                    'deploymentId', r.deployment_id,
                    'baselineDeploymentId', r.baseline_deployment_id,
                    'baseline', CASE WHEN b.id IS NOT NULL THEN jsonb_build_object(
                        'id', b.id, 'version', b.version, 'commitSha', b.commit_sha, 'deployedAt', b.deployed_at
                    ) END,
                    'release', jsonb_build_object('id', d.id, 'version', d.version,
                        'commitSha', d.commit_sha, 'deployedAt', d.deployed_at),
                    'status', CASE WHEN ambiguity.reason IS NULL AND t.result->>'status' = 'COLLECTED'
                                    AND c.result->>'status' = 'COLLECTED'
                                    AND g.result->>'status' IN ('REGRESSION_DETECTED', 'NO_REGRESSION_DETECTED')
                                    AND a.result->>'status' IN ('HYPOTHESES_FOUND', 'NOT_APPLICABLE')
                                    AND dependency.result->>'status' IN ('COLLECTED', 'NO_DEPENDENCIES_OBSERVED')
                                    THEN 'COMPLETE' ELSE 'PARTIAL' END,
                    'telemetry', t.result,
                    'changes', c.result,
                    'comparisonAmbiguity', ambiguity.reason,
                    'regression', CASE WHEN ambiguity.reason IS NULL THEN g.result
                        ELSE jsonb_build_object('status', 'INCONCLUSIVE', 'reason', ambiguity.reason) END,
                    'rootCauseAnalysis', CASE WHEN ambiguity.reason IS NULL THEN a.result
                        ELSE jsonb_build_object('status', 'INCONCLUSIVE', 'reason', ambiguity.reason) END,
                    'dependencyGraph', dependency.result,
                    'completedAt', clock_timestamp()
                )
                FROM pipeline_runs r
                JOIN deployments d ON d.id = r.deployment_id
                LEFT JOIN deployments b ON b.id = r.baseline_deployment_id
                JOIN pipeline_evidence t ON t.deployment_id = r.deployment_id AND t.kind = 'telemetry'
                JOIN pipeline_evidence c ON c.deployment_id = r.deployment_id AND c.kind = 'changes'
                JOIN pipeline_evidence g ON g.deployment_id = r.deployment_id AND g.kind = 'regression'
                JOIN pipeline_evidence a ON a.deployment_id = r.deployment_id AND a.kind = 'rca'
                JOIN pipeline_evidence dependency ON dependency.deployment_id = r.deployment_id AND dependency.kind = 'dependencies'
                CROSS JOIN LATERAL (
                    SELECT CASE
                        WHEN count(*) FILTER (WHERE neighbor.deployed_at = d.deployed_at
                            OR neighbor.deployed_at = b.deployed_at) > 0
                            THEN 'Multiple deployments share a rollout timestamp'
                        WHEN count(*) FILTER (WHERE neighbor.deployed_at < d.deployed_at
                            AND (b.id IS NULL OR neighbor.deployed_at > b.deployed_at)) > 0
                            THEN 'An earlier deployment arrived after the baseline was selected'
                        WHEN count(*) FILTER (WHERE neighbor.deployed_at > d.deployed_at
                            AND neighbor.deployed_at < d.deployed_at + t.window_seconds * interval '1 second') > 0
                            OR b.deployed_at > d.deployed_at - t.window_seconds * interval '1 second'
                            THEN 'Another rollout falls inside the observation windows'
                        END AS reason
                    FROM deployments neighbor
                    WHERE neighbor.project_id = d.project_id AND neighbor.service_key = d.service_key
                      AND neighbor.environment_key = d.environment_key AND neighbor.id <> d.id
                      AND (b.id IS NULL OR neighbor.id <> b.id)
                      AND neighbor.deployed_at >= COALESCE(b.deployed_at, '-infinity'::timestamptz)
                      AND neighbor.deployed_at < d.deployed_at + t.window_seconds * interval '1 second'
                ) ambiguity
                WHERE dependency.result IS NOT NULL AND a.result IS NOT NULL AND t.result IS NOT NULL AND c.result IS NOT NULL AND g.result IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM investigations i WHERE i.deployment_id = r.deployment_id
                )
                ORDER BY r.deployment_id LIMIT 100
                ON CONFLICT DO NOTHING
                """).update();
    }
}

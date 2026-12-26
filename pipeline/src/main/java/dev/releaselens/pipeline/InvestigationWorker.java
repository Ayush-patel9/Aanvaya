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
                    'status', CASE WHEN t.result->>'status' = 'COLLECTED'
                                    AND c.result->>'status' = 'COLLECTED' THEN 'COMPLETE' ELSE 'PARTIAL' END,
                    'telemetry', t.result,
                    'changes', c.result,
                    'regression', g.result,
                    'rootCauseAnalysis', a.result,
                    'dependencyGraph', dependency.result,
                    'completedAt', clock_timestamp()
                )
                FROM pipeline_runs r
                JOIN pipeline_evidence t ON t.deployment_id = r.deployment_id AND t.kind = 'telemetry'
                JOIN pipeline_evidence c ON c.deployment_id = r.deployment_id AND c.kind = 'changes'
                JOIN pipeline_evidence g ON g.deployment_id = r.deployment_id AND g.kind = 'regression'
                JOIN pipeline_evidence a ON a.deployment_id = r.deployment_id AND a.kind = 'rca'
                JOIN pipeline_evidence dependency ON dependency.deployment_id = r.deployment_id AND dependency.kind = 'dependencies'
                WHERE dependency.result IS NOT NULL AND a.result IS NOT NULL AND t.result IS NOT NULL AND c.result IS NOT NULL AND g.result IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM investigations i WHERE i.deployment_id = r.deployment_id
                )
                ORDER BY r.deployment_id LIMIT 100
                ON CONFLICT DO NOTHING
                """).update();
    }
}

package dev.releaselens.pipeline;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Component
class EvidenceJobs {
    private static final Logger LOG = LoggerFactory.getLogger(EvidenceJobs.class);
    private static final int MAX_ATTEMPTS = 3;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    EvidenceJobs(JdbcClient jdbc, TransactionTemplate transactions, ObjectMapper json) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
    }

    record Job(UUID deploymentId, UUID projectId, String repository, String serviceKey, String environmentKey, String version,
            String commitSha, OffsetDateTime deployedAt, String baselineVersion, String baselineCommitSha,
            int windowSeconds, int attempts, String telemetryResult, String regressionResult, String regressionRules) {
        boolean lastAttempt() {
            return attempts >= MAX_ATTEMPTS - 1;
        }
    }

    void process(String kind, Function<Job, Map<String, Object>> collect) {
        for (int index = 0; index < 10; index++) {
            if (!Boolean.TRUE.equals(transactions.execute(status -> processOne(kind, collect)))) {
                return;
            }
        }
    }

    private boolean processOne(String kind, Function<Job, Map<String, Object>> collect) {
        var due = jdbc.sql("""
                SELECT d.id AS deployment_id, d.project_id, p.repository, d.service_key, d.environment_key, d.version,
                       d.commit_sha, d.deployed_at, b.version AS baseline_version,
                       b.commit_sha AS baseline_commit_sha, e.window_seconds, e.attempts,
                       telemetry.result::text AS telemetry_result, regression.result::text AS regression_result, r.regression_rules::text AS regression_rules
                FROM pipeline_evidence e
                JOIN pipeline_runs r ON r.deployment_id = e.deployment_id
                JOIN deployments d ON d.id = e.deployment_id
                JOIN projects p ON p.id = d.project_id
                LEFT JOIN deployments b ON b.id = r.baseline_deployment_id
                LEFT JOIN pipeline_evidence telemetry ON e.kind = 'regression'
                    AND telemetry.deployment_id = e.deployment_id AND telemetry.kind = 'telemetry'
                LEFT JOIN pipeline_evidence regression ON e.kind = 'rca'
                    AND regression.deployment_id = e.deployment_id AND regression.kind = 'regression'
                WHERE (e.kind <> 'rca' OR regression.result IS NOT NULL)
                  AND (e.kind <> 'regression' OR telemetry.result IS NOT NULL)
                  AND e.kind = :kind AND e.result IS NULL AND e.available_at <= now()
                ORDER BY e.available_at, e.deployment_id LIMIT 1
                FOR UPDATE OF e SKIP LOCKED
                """).param("kind", kind).query(Job.class).optional();
        if (due.isEmpty()) {
            return false;
        }
        Job job = due.orElseThrow();
        Map<String, Object> result;
        try {
            result = collect.apply(job);
        } catch (EvidenceHttp.Unavailable unavailable) {
            LOG.warn("Evidence {} failed for deployment {} on attempt {}: {}",
                    kind, job.deploymentId(), job.attempts() + 1, unavailable.getMessage());
            if (!job.lastAttempt()) {
                jdbc.sql("""
                        UPDATE pipeline_evidence
                        SET attempts = attempts + 1, available_at = now() + :delay * interval '1 second',
                            last_error = :reason
                        WHERE deployment_id = :id AND kind = :kind
                        """)
                        .param("delay", 15 * (job.attempts() + 1))
                        .param("reason", unavailable.getMessage())
                        .param("id", job.deploymentId())
                        .param("kind", kind)
                        .update();
                return true;
            }
            result = Map.of("status", "UNAVAILABLE", "reason", unavailable.getMessage());
        }
        jdbc.sql("""
                UPDATE pipeline_evidence SET attempts = attempts + 1, result = CAST(:result AS jsonb)
                WHERE deployment_id = :id AND kind = :kind
                """)
                .param("result", json.writeValueAsString(result))
                .param("id", job.deploymentId())
                .param("kind", kind)
                .update();
        return true;
    }
}

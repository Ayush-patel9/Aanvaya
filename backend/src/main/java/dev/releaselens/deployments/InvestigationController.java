package dev.releaselens.deployments;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import dev.releaselens.PageResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
class InvestigationController {
    private static final Logger LOG = LoggerFactory.getLogger(InvestigationController.class);
    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean cacheEnabled;

    InvestigationController(JdbcClient jdbc, StringRedisTemplate redis, ObjectMapper json,
            @Value("${releaselens.investigation-cache-enabled}") boolean cacheEnabled) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.json = json;
        this.cacheEnabled = cacheEnabled;
    }

    record InvestigationRow(boolean queued, String report, String progress) {}

    record InvestigationSummary(UUID deploymentId, String status, String regressionStatus,
            int candidateCount, String dependencyStatus) {}

    @GetMapping("/api/v1/projects/{projectId}/investigations")
    ResponseEntity<List<InvestigationSummary>> recent(@PathVariable UUID projectId,
            @RequestParam(defaultValue = "100") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset,
            @RequestParam(name = "deploymentId", required = false) @Size(min = 1, max = 100)
                    List<UUID> deploymentIds) {
        boolean filtered = deploymentIds != null && !deploymentIds.isEmpty();
        var query = jdbc.sql("""
                SELECT d.id AS deployment_id,
                       COALESCE(i.report->>'status',
                           CASE WHEN o.deployment_id IS NULL THEN 'NOT_QUEUED' ELSE 'PENDING' END) AS status,
                       i.report #>> '{regression,status}' AS regression_status,
                       COALESCE(jsonb_array_length(i.report #> '{rootCauseAnalysis,candidates}'), 0) AS candidate_count,
                       i.report #>> '{dependencyGraph,status}' AS dependency_status
                FROM deployments d
                LEFT JOIN deployment_outbox o ON o.deployment_id = d.id
                LEFT JOIN investigations i ON i.deployment_id = d.id
                WHERE d.project_id = :project
                """ + (filtered ? " AND d.id IN (:deploymentIds) " : "") + """
                ORDER BY d.deployed_at DESC, d.id DESC LIMIT :limit OFFSET :offset
                """).param("project", projectId).param("limit", limit + 1).param("offset", offset);
        if (filtered) query.param("deploymentIds", deploymentIds);
        return PageResponse.of(query.query(InvestigationSummary.class).list(), limit);
    }

    @GetMapping("/api/v1/projects/{projectId}/deployments/{deploymentId}/investigation")
    ResponseEntity<?> get(@PathVariable UUID projectId, @PathVariable UUID deploymentId) {
        String key = "releaselens:investigation:v1:" + projectId + ":" + deploymentId;
        JsonNode cached = readCache(key);
        if (cached != null) {
            return ResponseEntity.ok(cached);
        }
        var row = jdbc.sql("""
                SELECT o.deployment_id IS NOT NULL AS queued, i.report::text AS report,
                    CASE WHEN i.deployment_id IS NULL AND o.deployment_id IS NOT NULL THEN
                        jsonb_build_object(
                            'deploymentId', d.id, 'status', 'PENDING',
                            'receivedAt', d.received_at, 'publishedAt', o.published_at,
                            'phase', CASE WHEN o.published_at IS NULL THEN 'OUTBOX'
                                WHEN r.deployment_id IS NULL THEN 'KAFKA_CONSUMER'
                                WHEN evidence.pending = 0 THEN 'ASSEMBLY' ELSE 'EVIDENCE' END,
                            'overdue', r.deployment_id IS NULL
                                AND COALESCE(o.published_at, d.received_at) < now() - interval '60 seconds',
                            'evidence', COALESCE(evidence.jobs, '[]'::jsonb)
                        )::text END AS progress
                FROM deployments d LEFT JOIN deployment_outbox o ON o.deployment_id = d.id
                LEFT JOIN investigations i ON i.deployment_id = d.id
                LEFT JOIN pipeline_runs r ON r.deployment_id = d.id
                LEFT JOIN LATERAL (
                    SELECT count(*) FILTER (WHERE e.result IS NULL) AS pending,
                        jsonb_agg(jsonb_build_object(
                            'kind', e.kind, 'attempts', e.attempts, 'availableAt', e.available_at,
                            'status', COALESCE(e.result->>'status', CASE
                                WHEN prerequisite.kind IS NOT NULL AND prerequisite.result IS NULL THEN 'BLOCKED'
                                WHEN e.available_at > now() AND e.attempts > 0 THEN 'RETRY_SCHEDULED'
                                WHEN e.available_at > now() THEN 'SCHEDULED'
                                WHEN e.available_at < now() - interval '60 seconds' THEN 'OVERDUE'
                                ELSE 'DUE' END),
                            'reason', CASE WHEN e.result IS NULL THEN e.last_error ELSE e.result->>'reason' END,
                            'waitsFor', CASE WHEN prerequisite.result IS NULL THEN prerequisite.kind END
                        ) ORDER BY e.kind) AS jobs
                    FROM pipeline_evidence e LEFT JOIN pipeline_evidence prerequisite
                        ON prerequisite.deployment_id = e.deployment_id AND prerequisite.kind = CASE e.kind
                            WHEN 'regression' THEN 'telemetry' WHEN 'rca' THEN 'regression' END
                    WHERE e.deployment_id = r.deployment_id
                ) evidence ON i.deployment_id IS NULL
                WHERE d.project_id = :project AND d.id = :deployment
                """)
                .param("project", projectId)
                .param("deployment", deploymentId)
                .query(InvestigationRow.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Deployment not found"));
        if (row.report() != null) {
            JsonNode report = json.readTree(row.report());
            writeCache(key, row.report());
            return ResponseEntity.ok(report);
        }
        if (row.queued()) {
            return ResponseEntity.accepted().header("Retry-After", "10")
                    .body(json.readTree(row.progress()));
        }
        return ResponseEntity.ok(Map.of("deploymentId", deploymentId, "status", "NOT_QUEUED"));
    }

    private JsonNode readCache(String key) {
        if (!cacheEnabled) {
            return null;
        }
        try {
            String report = redis.opsForValue().get(key);
            return report == null ? null : json.readTree(report);
        } catch (DataAccessException | JacksonException failure) {
            LOG.debug("Investigation cache read failed", failure);
            return null;
        }
    }

    private void writeCache(String key, String report) {
        if (cacheEnabled) {
            try {
                redis.opsForValue().set(key, report, Duration.ofMinutes(5));
            } catch (DataAccessException failure) {
                LOG.debug("Investigation cache write failed", failure);
            }
        }
    }
}

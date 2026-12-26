package dev.releaselens.deployments;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

    record InvestigationRow(boolean queued, String report) {}

    record InvestigationSummary(UUID deploymentId, String status, String regressionStatus,
            int candidateCount, String dependencyStatus) {}

    @GetMapping("/api/v1/projects/{projectId}/investigations")
    List<InvestigationSummary> recent(@PathVariable UUID projectId) {
        return jdbc.sql("""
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
                ORDER BY d.deployed_at DESC, d.id DESC LIMIT 100
                """).param("project", projectId).query(InvestigationSummary.class).list();
    }

    @GetMapping("/api/v1/projects/{projectId}/deployments/{deploymentId}/investigation")
    ResponseEntity<?> get(@PathVariable UUID projectId, @PathVariable UUID deploymentId) {
        String key = "releaselens:investigation:v1:" + projectId + ":" + deploymentId;
        JsonNode cached = readCache(key);
        if (cached != null) {
            return ResponseEntity.ok(cached);
        }
        var row = jdbc.sql("""
                SELECT o.deployment_id IS NOT NULL AS queued, i.report::text AS report
                FROM deployments d LEFT JOIN deployment_outbox o ON o.deployment_id = d.id
                LEFT JOIN investigations i ON i.deployment_id = d.id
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
                    .body(Map.of("deploymentId", deploymentId, "status", "PENDING"));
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

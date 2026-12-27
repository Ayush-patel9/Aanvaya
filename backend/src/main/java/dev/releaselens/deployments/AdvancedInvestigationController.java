package dev.releaselens.deployments;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/deployments/{deploymentId}/investigation")
class AdvancedInvestigationController {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final InvestigationIntegrations integrations;

    AdvancedInvestigationController(JdbcClient jdbc, ObjectMapper json, InvestigationIntegrations integrations) {
        this.jdbc = jdbc;
        this.json = json;
        this.integrations = integrations;
    }

    record Release(String repository, String serviceKey, String environmentKey, String version, String report) {}
    record Incident(UUID deploymentId, String version, OffsetDateTime deployedAt, String operation, String signal) {}
    record Processing(OffsetDateTime publishedAt, OffsetDateTime consumedAt, Integer kafkaPartition, Long kafkaOffset) {}
    record Advanced(List<Incident> historicalIncidents, JsonNode brief, InvestigationIntegrations.Issue issue,
            boolean llmEnabled, boolean issuesEnabled, String repository, Processing processing) {}

    @GetMapping("/advanced")
    Advanced get(@PathVariable UUID projectId, @PathVariable UUID deploymentId) {
        var release = release(projectId, deploymentId);
        var processing = jdbc.sql("""
                SELECT o.published_at, r.consumed_at, r.kafka_partition, r.kafka_offset
                FROM deployments d
                LEFT JOIN deployment_outbox o ON o.deployment_id = d.id
                LEFT JOIN pipeline_runs r ON r.deployment_id = d.id
                WHERE d.id = :id
                """).param("id", deploymentId).query(Processing.class).single();
        return new Advanced(history(deploymentId), savedBrief(deploymentId), issue(deploymentId),
                integrations.llmEnabled(), integrations.issuesEnabled(), release.repository(), processing);
    }

    @PutMapping("/brief")
    JsonNode brief(@PathVariable UUID projectId, @PathVariable UUID deploymentId) {
        Release release = release(projectId, deploymentId);
        JsonNode report = completedReport(release);
        JsonNode previous = savedBrief(deploymentId);
        if (previous != null) return previous;
        var incidents = history(deploymentId);
        var evidence = Map.<String, Object>of("deploymentId", deploymentId,
                "release", Map.of("version", release.version(), "serviceKey", release.serviceKey(),
                        "environmentKey", release.environmentKey()),
                "baseline", report.path("baseline"), "telemetry", report.path("telemetry"),
                "regression", report.path("regression"), "rootCauseAnalysis", report.path("rootCauseAnalysis"),
                "changedFileCount", report.path("changes").path("files").size(), "historicalIncidents", incidents);
        var brief = integrations.brief(evidence, incidents.stream().map(i -> i.deploymentId().toString()).toList());
        jdbc.sql("""
                INSERT INTO investigation_briefs(deployment_id, result) VALUES (:id, CAST(:brief AS jsonb))
                ON CONFLICT (deployment_id) DO NOTHING
                """).param("id", deploymentId).param("brief", json.writeValueAsString(brief)).update();
        return savedBrief(deploymentId);
    }

    @PutMapping("/github-issue")
    InvestigationIntegrations.Issue fileIssue(@PathVariable UUID projectId, @PathVariable UUID deploymentId) {
        Release release = release(projectId, deploymentId);
        JsonNode report = completedReport(release);
        String status = report.path("regression").path("status").asString("UNKNOWN");
        if (!"REGRESSION_DETECTED".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A detected regression is required to create an issue");
        }
        var existing = issue(deploymentId);
        if (existing != null) return existing;
        if (!integrations.issuesEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GitHub issue creation is not configured");
        }
        int reserved = jdbc.sql("""
                INSERT INTO investigation_issues(deployment_id, status) VALUES (:id, 'SUBMITTING')
                ON CONFLICT DO NOTHING
                """).param("id", deploymentId).update();
        if (reserved == 0) {
            var concurrent = issue(deploymentId);
            if (concurrent != null) return concurrent;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Retry after the current issue request finishes");
        }
        String title = "ReleaseLens regression in " + release.serviceKey() + " (" + release.version() + ")";
        String body = """
                ReleaseLens detected a regression after a deployment to `%s`.

                Deployment ID: `%s`

                Review the telemetry comparison and trace hypotheses in the ReleaseLens investigation.
                """.formatted(release.environmentKey(), deploymentId);
        try {
            var created = integrations.publish(release.repository(), title, body);
            jdbc.sql("""
                    UPDATE investigation_issues SET status = 'CREATED', number = :number, url = :url
                    WHERE deployment_id = :id
                    """).param("id", deploymentId).param("number", created.number()).param("url", created.url()).update();
            return created;
        } catch (InvestigationIntegrations.IssueRejected rejected) {
            jdbc.sql("DELETE FROM investigation_issues WHERE deployment_id = :id").param("id", deploymentId).update();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, rejected.getMessage());
        } catch (RuntimeException uncertain) {
            jdbc.sql("UPDATE investigation_issues SET status = 'NEEDS_REVIEW' WHERE deployment_id = :id AND status = 'SUBMITTING'")
                    .param("id", deploymentId).update();
            throw uncertain;
        }
    }

    private Release release(UUID projectId, UUID deploymentId) {
        return jdbc.sql("""
                SELECT p.repository, d.service_key, d.environment_key, d.version, i.report::text AS report
                FROM deployments d JOIN projects p ON p.id = d.project_id
                LEFT JOIN investigations i ON i.deployment_id = d.id
                WHERE d.project_id = :project AND d.id = :id
                """).param("project", projectId).param("id", deploymentId).query(Release.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Deployment not found"));
    }

    private JsonNode completedReport(Release release) {
        if (release.report() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Wait for the investigation report");
        }
        return json.readTree(release.report());
    }

    private List<Incident> history(UUID deploymentId) {
        return jdbc.sql("""
                SELECT * FROM prior_confirmed_incidents(:id)
                ORDER BY deployed_at DESC, deployment_id LIMIT 5
                """).param("id", deploymentId).query(Incident.class).list();
    }

    private JsonNode savedBrief(UUID deploymentId) {
        return jdbc.sql("SELECT result::text FROM investigation_briefs WHERE deployment_id = :id")
                .param("id", deploymentId).query(String.class).optional().map(json::readTree).orElse(null);
    }

    private InvestigationIntegrations.Issue issue(UUID deploymentId) {
        return jdbc.sql("SELECT status, number, url FROM investigation_issues WHERE deployment_id = :id")
                .param("id", deploymentId).query(InvestigationIntegrations.Issue.class).optional().orElse(null);
    }
}

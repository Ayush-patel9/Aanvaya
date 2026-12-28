package dev.releaselens.deployments;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import dev.releaselens.catalog.ProjectCatalog;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/outbox/backfill")
class OutboxBackfillController {
    private static final int MAX_BATCH = 500;

    private final JdbcClient jdbc;
    private final ProjectCatalog catalog;

    OutboxBackfillController(JdbcClient jdbc, ProjectCatalog catalog) {
        this.jdbc = jdbc;
        this.catalog = catalog;
    }

    record PreviewDeployment(
            UUID id,
            String serviceKey,
            String environmentKey,
            String version,
            OffsetDateTime deployedAt,
            boolean hasOutboxEntry,
            boolean hasPipelineRun) {
    }

    record BackfillPreview(
            UUID projectId,
            OffsetDateTime from,
            OffsetDateTime to,
            int count,
            List<PreviewDeployment> deployments) {
    }

    record BackfillRequest(
            @NotNull OffsetDateTime from,
            @NotNull OffsetDateTime to,
            @Size(max = MAX_BATCH) List<UUID> deploymentIds) {
    }

    record BackfillResult(
            UUID projectId,
            int matchedCount,
            int enqueuedCount,
            int alreadyEnqueuedCount,
            List<UUID> enqueuedDeploymentIds) {
    }

    @GetMapping("/preview")
    BackfillPreview preview(
            @PathVariable UUID projectId,
            @RequestParam OffsetDateTime from,
            @RequestParam OffsetDateTime to,
            @RequestParam(defaultValue = "100") @Min(1) @Max(MAX_BATCH) int limit) {
        validateRange(from, to);
        catalog.requireProject(projectId);
        List<PreviewDeployment> rows = jdbc.sql("""
                SELECT d.id, d.service_key, d.environment_key, d.version, d.deployed_at,
                       (o.deployment_id IS NOT NULL) AS has_outbox_entry,
                       (r.deployment_id IS NOT NULL) AS has_pipeline_run
                FROM deployments d
                LEFT JOIN deployment_outbox o ON o.deployment_id = d.id
                LEFT JOIN pipeline_runs r ON r.deployment_id = d.id
                WHERE d.project_id = :projectId
                  AND d.deployed_at >= :from
                  AND d.deployed_at <= :to
                ORDER BY d.deployed_at ASC, d.id ASC
                LIMIT :limit
                """)
                .param("projectId", projectId)
                .param("from", from)
                .param("to", to)
                .param("limit", limit)
                .query(PreviewDeployment.class)
                .list();
        return new BackfillPreview(projectId, from, to, rows.size(), rows);
    }

    @PostMapping
    @Transactional
    BackfillResult backfill(@PathVariable UUID projectId, @Valid @RequestBody BackfillRequest request) {
        validateRange(request.from(), request.to());
        catalog.requireProject(projectId);

        List<UUID> matched;
        if (request.deploymentIds() != null && !request.deploymentIds().isEmpty()) {
            matched = jdbc.sql("""
                    SELECT id FROM deployments
                    WHERE project_id = :projectId
                      AND deployed_at >= :from
                      AND deployed_at <= :to
                      AND id IN (:ids)
                    ORDER BY deployed_at ASC, id ASC
                    """)
                    .param("projectId", projectId)
                    .param("from", request.from())
                    .param("to", request.to())
                    .param("ids", request.deploymentIds())
                    .query(UUID.class)
                    .list();
        } else {
            matched = jdbc.sql("""
                    SELECT id FROM deployments
                    WHERE project_id = :projectId
                      AND deployed_at >= :from
                      AND deployed_at <= :to
                    ORDER BY deployed_at ASC, id ASC
                    LIMIT :limit
                    """)
                    .param("projectId", projectId)
                    .param("from", request.from())
                    .param("to", request.to())
                    .param("limit", MAX_BATCH)
                    .query(UUID.class)
                    .list();
        }

        if (matched.isEmpty()) {
            return new BackfillResult(projectId, 0, 0, 0, List.of());
        }

        // Preserve existing deployment UUIDs and ensure exactly one outbox row per deployment.
        List<UUID> enqueued = jdbc.sql("""
                INSERT INTO deployment_outbox (deployment_id)
                SELECT id FROM deployments
                WHERE project_id = :projectId AND id IN (:ids)
                ON CONFLICT (deployment_id) DO NOTHING
                RETURNING deployment_id
                """)
                .param("projectId", projectId)
                .param("ids", matched)
                .query(UUID.class)
                .list();

        return new BackfillResult(
                projectId,
                matched.size(),
                enqueued.size(),
                matched.size() - enqueued.size(),
                enqueued);
    }

    private static void validateRange(OffsetDateTime from, OffsetDateTime to) {
        if (from.isAfter(to)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "'from' must not be after 'to'");
        }
    }
}

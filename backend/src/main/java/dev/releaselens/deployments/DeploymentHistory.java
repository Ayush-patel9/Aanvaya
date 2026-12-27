package dev.releaselens.deployments;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import dev.releaselens.catalog.ProjectCatalog;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class DeploymentHistory {
    private static final String GITHUB_ACTIONS = "github-actions";
    private static final String GITHUB_WEBHOOK = "github-webhook";
    private static final int CACHED_DEPLOYMENTS = 101;
    private static final DataClassRowMapper<Deployment> DEPLOYMENT_ROW = new DataClassRowMapper<>(Deployment.class);

    private final JdbcClient jdbc;
    private final ProjectCatalog catalog;
    private final DeploymentCache cache;

    DeploymentHistory(JdbcClient jdbc, ProjectCatalog catalog, DeploymentCache cache) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.cache = cache;
    }

    record Deployment(UUID id, UUID projectId, String serviceKey, String environmentKey, String provider,
            String externalDeploymentId, String version, String commitSha, OffsetDateTime deployedAt,
            OffsetDateTime receivedAt) {}

    record Registration(Deployment deployment, boolean created) {}
    record DeploymentDetail(Deployment deployment, UUID previousDeploymentId) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Registration register(UUID projectId, String authorization, DeploymentController.DeploymentReport report) {
        String repository = catalog.ingestionRepository(projectId, authorization);
        if (!repository.equalsIgnoreCase(report.repository())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Repository does not match the registered project");
        }
        return persist(projectId, GITHUB_ACTIONS, report);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Registration registerGitHubWebhook(UUID projectId, DeploymentController.DeploymentReport report) {
        return persist(projectId, GITHUB_WEBHOOK, report);
    }

    private Registration persist(UUID projectId, String provider, DeploymentController.DeploymentReport report) {
        catalog.requireTarget(projectId, report.serviceKey(), report.environmentKey());
        OffsetDateTime deployedAt = parseDeploymentTime(report.deployedAt());
        String commitSha = report.commitSha().toLowerCase(Locale.ROOT);

        var inserted = jdbc.sql("""
                WITH inserted AS (
                    INSERT INTO deployments
                        (project_id, service_key, environment_key, provider, external_deployment_id,
                         version, commit_sha, deployed_at)
                    VALUES
                        (:projectId, :serviceKey, :environmentKey, :provider, :externalId,
                         :version, :commitSha, :deployedAt)
                    ON CONFLICT ON CONSTRAINT deployments_rollout_identity DO NOTHING
                    RETURNING *
                ), queued AS (
                    INSERT INTO deployment_outbox (deployment_id) SELECT id FROM inserted
                ), revised AS (
                    UPDATE projects SET deployment_revision = deployment_revision + 1
                    WHERE id = :projectId AND EXISTS (SELECT 1 FROM inserted)
                )
                SELECT * FROM inserted
                """)
                .param("projectId", projectId)
                .param("serviceKey", report.serviceKey())
                .param("environmentKey", report.environmentKey())
                .param("provider", provider)
                .param("externalId", report.externalDeploymentId())
                .param("version", report.version())
                .param("commitSha", commitSha)
                .param("deployedAt", deployedAt)
                .query(Deployment.class)
                .optional();
        if (inserted.isPresent()) {
            return new Registration(inserted.get(), true);
        }

        // A separate statement sees the winning row even when a concurrent insert caused the conflict.
        Deployment existing = jdbc.sql("""
                SELECT * FROM deployments
                WHERE project_id = :projectId AND service_key = :serviceKey
                  AND environment_key = :environmentKey AND provider = :provider
                  AND external_deployment_id = :externalId
                """)
                .param("projectId", projectId)
                .param("serviceKey", report.serviceKey())
                .param("environmentKey", report.environmentKey())
                .param("provider", provider)
                .param("externalId", report.externalDeploymentId())
                .query(Deployment.class)
                .single();
        if (!existing.version().equals(report.version())
                || !existing.commitSha().equals(commitSha)
                || (GITHUB_ACTIONS.equals(provider) && !existing.deployedAt().isEqual(deployedAt))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Deployment ID is already registered with different metadata");
        }
        return new Registration(existing, false);
    }

    List<Deployment> list(UUID projectId, String serviceKey, String environmentKey, String query, int limit, int offset) {
        if (cache.enabled() && serviceKey == null && environmentKey == null && query.isEmpty() && offset == 0) {
            long revision = jdbc.sql("SELECT deployment_revision FROM projects WHERE id = :id")
                    .param("id", projectId).query(Long.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found"));
            var recent = cache.recent(projectId, revision,
                    () -> select(projectId, null, null, "", CACHED_DEPLOYMENTS, 0));
            return recent.subList(0, Math.min(limit, recent.size()));
        }
        catalog.requireProject(projectId);
        return select(projectId, serviceKey, environmentKey, query, limit, offset);
    }

    private List<Deployment> select(UUID projectId, String serviceKey, String environmentKey, String query,
            int limit, int offset) {
        return jdbc.sql("""
                SELECT * FROM deployments
                WHERE project_id = :projectId
                  AND service_key = COALESCE(:serviceKey, service_key)
                  AND environment_key = COALESCE(:environmentKey, environment_key)
                  AND (:query = '' OR strpos(lower(service_key), lower(:query)) > 0
                       OR strpos(lower(environment_key), lower(:query)) > 0
                       OR strpos(lower(version), lower(:query)) > 0
                       OR strpos(commit_sha, lower(:query)) > 0)
                ORDER BY deployed_at DESC, id DESC LIMIT :limit OFFSET :offset
                """)
                .param("projectId", projectId)
                .param("serviceKey", serviceKey, Types.VARCHAR)
                .param("environmentKey", environmentKey, Types.VARCHAR)
                .param("query", query, Types.VARCHAR)
                .param("limit", limit)
                .param("offset", offset)
                .query(Deployment.class)
                .list();
    }

    DeploymentDetail get(UUID projectId, UUID deploymentId) {
        return jdbc.sql("""
                SELECT d.*, (
                    SELECT earlier.id FROM deployments earlier
                    WHERE earlier.project_id = d.project_id AND earlier.service_key = d.service_key
                      AND earlier.environment_key = d.environment_key AND earlier.deployed_at < d.deployed_at
                    ORDER BY earlier.deployed_at DESC, earlier.id DESC LIMIT 1
                ) AS previous_deployment_id
                FROM deployments d WHERE d.project_id = :projectId AND d.id = :id
                """)
                .param("projectId", projectId)
                .param("id", deploymentId)
                .query((rs, row) -> new DeploymentDetail(DEPLOYMENT_ROW.mapRow(rs, row),
                        rs.getObject("previous_deployment_id", UUID.class)))
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Deployment not found"));
    }

    private OffsetDateTime parseDeploymentTime(String value) {
        try {
            OffsetDateTime utc = OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC);
            if (utc.getYear() >= 1 && utc.getYear() <= 9999) {
                return utc.truncatedTo(ChronoUnit.MICROS);
            }
        } catch (DateTimeParseException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "deployedAt must be an ISO-8601 timestamp with a UTC offset", exception);
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "deployedAt is outside the supported year range");
    }
}

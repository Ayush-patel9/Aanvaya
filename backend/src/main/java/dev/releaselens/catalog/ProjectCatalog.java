package dev.releaselens.catalog;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import dev.releaselens.access.BearerTokens;
import dev.releaselens.access.InvalidIngestionToken;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ProjectCatalog {
    public static final String KEY_PATTERN = "[a-z0-9]+(?:-[a-z0-9]+)*";
    public static final String REPOSITORY_PATTERN = "[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+";

    private final JdbcClient jdbc;

    ProjectCatalog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    record Project(UUID id, String slug, String name, String repository, OffsetDateTime createdAt) {}
    record CreatedProject(Project project, String ingestionToken) {}
    record RotatedToken(String ingestionToken) {}
    record TargetKey(String key) {}
    private record IngestionAccess(String repository, byte[] digest) {}

    CreatedProject create(String slug, String name, String repository) {
        String token = BearerTokens.generate();
        Project project = jdbc.sql("""
                INSERT INTO projects (slug, name, repository, ingestion_token_digest)
                VALUES (:slug, :name, :repository, :digest)
                ON CONFLICT (slug) DO NOTHING
                RETURNING id, slug, name, repository, created_at
                """)
                .param("slug", slug)
                .param("name", name.strip())
                .param("repository", repository.toLowerCase(Locale.ROOT))
                .param("digest", BearerTokens.digest(token))
                .query(Project.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Project slug already registered"));
        return new CreatedProject(project, token);
    }

    List<Project> list(int limit, int offset) {
        return jdbc.sql("""
                SELECT id, slug, name, repository, created_at
                FROM projects ORDER BY slug LIMIT :limit OFFSET :offset
                """)
                .param("limit", limit)
                .param("offset", offset)
                .query(Project.class)
                .list();
    }

    List<Project> listForUser(UUID userId, int limit, int offset) {
        if (userId == null) {
            return List.of();
        }
        return jdbc.sql("""
                SELECT p.id, p.slug, p.name, p.repository, p.created_at
                FROM projects p
                JOIN project_memberships m ON m.project_id = p.id
                WHERE m.user_id = :userId
                ORDER BY p.slug LIMIT :limit OFFSET :offset
                """)
                .param("userId", userId)
                .param("limit", limit)
                .param("offset", offset)
                .query(Project.class)
                .list();
    }

    Project get(UUID projectId) {
        return jdbc.sql("""
                SELECT id, slug, name, repository, created_at
                FROM projects WHERE id = :projectId
                """)
                .param("projectId", projectId)
                .query(Project.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found"));
    }

    public void requireProject(UUID projectId) {
        get(projectId);
    }

    RotatedToken rotateToken(UUID projectId) {
        String token = BearerTokens.generate();
        int updated = jdbc.sql("UPDATE projects SET ingestion_token_digest = :digest WHERE id = :projectId")
                .param("digest", BearerTokens.digest(token))
                .param("projectId", projectId)
                .update();
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found");
        }
        return new RotatedToken(token);
    }

    TargetKey registerService(UUID projectId, String key) {
        get(projectId);
        return jdbc.sql("""
                INSERT INTO services (project_id, key) VALUES (:projectId, :key)
                ON CONFLICT DO NOTHING RETURNING key
                """)
                .param("projectId", projectId)
                .param("key", key)
                .query(TargetKey.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Service already registered"));
    }

    List<TargetKey> listServices(UUID projectId, int limit, int offset) {
        get(projectId);
        return jdbc.sql("""
                SELECT key FROM services WHERE project_id = :projectId
                ORDER BY key LIMIT :limit OFFSET :offset
                """)
                .param("projectId", projectId)
                .param("limit", limit)
                .param("offset", offset)
                .query(TargetKey.class)
                .list();
    }

    TargetKey registerEnvironment(UUID projectId, String key) {
        get(projectId);
        return jdbc.sql("""
                INSERT INTO environments (project_id, key) VALUES (:projectId, :key)
                ON CONFLICT DO NOTHING RETURNING key
                """)
                .param("projectId", projectId)
                .param("key", key)
                .query(TargetKey.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Environment already registered"));
    }

    List<TargetKey> listEnvironments(UUID projectId, int limit, int offset) {
        get(projectId);
        return jdbc.sql("""
                SELECT key FROM environments WHERE project_id = :projectId
                ORDER BY key LIMIT :limit OFFSET :offset
                """)
                .param("projectId", projectId)
                .param("limit", limit)
                .param("offset", offset)
                .query(TargetKey.class)
                .list();
    }

    public String ingestionRepository(UUID projectId, String authorization) {
        IngestionAccess access = jdbc.sql("""
                SELECT repository, ingestion_token_digest FROM projects WHERE id = :projectId
                """)
                .param("projectId", projectId)
                .query((row, rowNumber) -> new IngestionAccess(row.getString("repository"),
                        row.getBytes("ingestion_token_digest")))
                .optional()
                .orElseThrow(InvalidIngestionToken::new);
        if (!BearerTokens.matches(authorization, access.digest())) {
            throw new InvalidIngestionToken();
        }
        return access.repository();
    }

    public void requireTarget(UUID projectId, String serviceKey, String environmentKey) {
        boolean registered = jdbc.sql("""
                SELECT EXISTS (SELECT FROM services WHERE project_id = :projectId AND key = :serviceKey)
                   AND EXISTS (SELECT FROM environments WHERE project_id = :projectId AND key = :environmentKey)
                """)
                .param("projectId", projectId)
                .param("serviceKey", serviceKey)
                .param("environmentKey", environmentKey)
                .query(Boolean.class)
                .single();
        if (!registered) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Service or environment is not registered");
        }
    }
}

package dev.releaselens.access;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ProjectAccessService {
    private final JdbcClient jdbc;

    public ProjectAccessService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record MembershipView(
            UUID projectId,
            UUID userId,
            String username,
            ProjectRole role,
            String grantedBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    public boolean hasAccess(AuthenticatedPrincipal principal, UUID projectId, ProjectRole required) {
        if (principal == null) {
            return false;
        }
        if (principal.role() == Role.ADMIN) {
            return true;
        }
        if (principal.userId() == null) {
            return false;
        }
        Optional<ProjectRole> assigned = jdbc.sql("""
                SELECT role FROM project_memberships
                WHERE project_id = :projectId AND user_id = :userId
                """)
                .param("projectId", projectId)
                .param("userId", principal.userId())
                .query(ProjectRole.class)
                .optional();
        return assigned.map(role -> role.satisfies(required)).orElse(false);
    }

    public MembershipView grant(UUID projectId, UUID userId, ProjectRole role, String grantedBy) {
        boolean projectExists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM projects WHERE id = :id)")
                .param("id", projectId).query(Boolean.class).single();
        if (!projectExists) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found");
        }
        boolean userExists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM users WHERE id = :id)")
                .param("id", userId).query(Boolean.class).single();
        if (!userExists) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
        }
        jdbc.sql("""
                INSERT INTO project_memberships (project_id, user_id, role, granted_by, updated_at)
                VALUES (:projectId, :userId, :role, :grantedBy, now())
                ON CONFLICT (project_id, user_id) DO UPDATE SET
                    role = EXCLUDED.role,
                    granted_by = EXCLUDED.granted_by,
                    updated_at = now()
                """)
                .param("projectId", projectId)
                .param("userId", userId)
                .param("role", role.name())
                .param("grantedBy", grantedBy)
                .update();

        return jdbc.sql("""
                SELECT m.project_id, m.user_id, u.username, m.role, m.granted_by, m.created_at, m.updated_at
                FROM project_memberships m
                JOIN users u ON u.id = m.user_id
                WHERE m.project_id = :projectId AND m.user_id = :userId
                """)
                .param("projectId", projectId)
                .param("userId", userId)
                .query(MembershipView.class)
                .single();
    }

    public List<MembershipView> listMembers(UUID projectId) {
        return jdbc.sql("""
                SELECT m.project_id, m.user_id, u.username, m.role, m.granted_by, m.created_at, m.updated_at
                FROM project_memberships m
                JOIN users u ON u.id = m.user_id
                WHERE m.project_id = :projectId
                ORDER BY u.username
                """)
                .param("projectId", projectId)
                .query(MembershipView.class)
                .list();
    }

    public void revoke(UUID projectId, UUID userId) {
        int deleted = jdbc.sql("""
                DELETE FROM project_memberships
                WHERE project_id = :projectId AND user_id = :userId
                """)
                .param("projectId", projectId)
                .param("userId", userId)
                .update();
        if (deleted == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Project membership not found");
        }
    }
}

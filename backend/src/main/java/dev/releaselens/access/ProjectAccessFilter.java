package dev.releaselens.access;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class ProjectAccessFilter extends OncePerRequestFilter {
    private static final Pattern PROJECT_PATH = Pattern.compile("^/api/v1/projects/([0-9a-fA-F-]{36})(/.*)?$");

    private final ProjectAccessService projectAccess;

    public ProjectAccessFilter(ProjectAccessService projectAccess) {
        this.projectAccess = projectAccess;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof AuthenticatedPrincipal principal)) {
            chain.doFilter(request, response);
            return;
        }
        // Global administrators retain cross-project access.
        if (principal.role() == Role.ADMIN) {
            chain.doFilter(request, response);
            return;
        }

        String path = request.getRequestURI();
        UUID projectId = extractProjectId(path, request.getParameter("projectId"));
        if (projectId == null) {
            chain.doFilter(request, response);
            return;
        }

        ProjectRole required = requiredRole(request.getMethod(), path);
        if (!projectAccess.hasAccess(principal, projectId, required)) {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(
                    "{\"type\":\"about:blank\",\"title\":\"Forbidden\",\"status\":403,"
                            + "\"detail\":\"Insufficient project-level access (" + required.name() + " required).\"}");
            return;
        }

        chain.doFilter(request, response);
    }

    static UUID extractProjectId(String path, String queryProjectId) {
        if (path == null) {
            return null;
        }
        Matcher matcher = PROJECT_PATH.matcher(path);
        if (matcher.matches()) {
            return parseUuid(matcher.group(1));
        }
        if ((path.equals("/api/v1/knowledge/search") || path.equals("/api/v1/knowledge/graph"))
                && queryProjectId != null && !queryProjectId.isBlank()) {
            return parseUuid(queryProjectId);
        }
        return null;
    }

    static ProjectRole requiredRole(String method, String path) {
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)) {
            return ProjectRole.PROJECT_VIEWER;
        }
        if (path != null && (path.endsWith("/ingestion-token")
                || path.endsWith("/github-webhook")
                || path.endsWith("/services")
                || path.endsWith("/environments")
                || path.contains("/regression-rules")
                || path.contains("/members"))) {
            return ProjectRole.PROJECT_ADMIN;
        }
        return ProjectRole.PROJECT_OPERATOR;
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}

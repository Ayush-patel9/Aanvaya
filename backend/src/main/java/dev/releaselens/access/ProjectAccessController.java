package dev.releaselens.access;

import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/members")
class ProjectAccessController {
    private final ProjectAccessService projectAccess;

    ProjectAccessController(ProjectAccessService projectAccess) {
        this.projectAccess = projectAccess;
    }

    record GrantRoleRequest(@NotNull ProjectRole role) {
    }

    record Capabilities(boolean canOperate, boolean canManageTargets) {}

    @GetMapping("/capabilities")
    Capabilities capabilities(@PathVariable UUID projectId, @AuthenticationPrincipal AuthenticatedPrincipal caller) {
        boolean canWrite = caller != null && caller.role() != Role.VIEWER;
        return new Capabilities(
                canWrite && projectAccess.hasAccess(caller, projectId, ProjectRole.PROJECT_OPERATOR),
                canWrite && projectAccess.hasAccess(caller, projectId, ProjectRole.PROJECT_ADMIN));
    }

    @GetMapping
    List<ProjectAccessService.MembershipView> list(
            @PathVariable UUID projectId,
            @AuthenticationPrincipal AuthenticatedPrincipal caller) {
        requireProjectAdmin(caller, projectId);
        return projectAccess.listMembers(projectId);
    }

    @PutMapping("/{userId}")
    ProjectAccessService.MembershipView grant(
            @PathVariable UUID projectId,
            @PathVariable UUID userId,
            @Valid @RequestBody GrantRoleRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal caller) {
        requireProjectAdmin(caller, projectId);
        return projectAccess.grant(projectId, userId, request.role(), caller.username());
    }

    @DeleteMapping("/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(
            @PathVariable UUID projectId,
            @PathVariable UUID userId,
            @AuthenticationPrincipal AuthenticatedPrincipal caller) {
        requireProjectAdmin(caller, projectId);
        projectAccess.revoke(projectId, userId);
    }

    private void requireProjectAdmin(AuthenticatedPrincipal caller, UUID projectId) {
        if (!projectAccess.hasAccess(caller, projectId, ProjectRole.PROJECT_ADMIN)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "PROJECT_ADMIN or global ADMIN access required");
        }
    }
}

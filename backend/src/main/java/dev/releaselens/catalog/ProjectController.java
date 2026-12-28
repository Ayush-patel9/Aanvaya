package dev.releaselens.catalog;

import static dev.releaselens.catalog.ProjectCatalog.KEY_PATTERN;
import static dev.releaselens.catalog.ProjectCatalog.REPOSITORY_PATTERN;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import dev.releaselens.PageResponse;
import dev.releaselens.access.AuthenticatedPrincipal;
import dev.releaselens.access.Role;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects")
class ProjectController {
    private final ProjectCatalog catalog;

    ProjectController(ProjectCatalog catalog) {
        this.catalog = catalog;
    }

    record NewProject(
            @NotBlank @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String slug,
            @NotBlank @Size(max = 120) @Pattern(regexp = "[^\\p{Cntrl}]+") String name,
            @NotBlank @Size(max = 150) @Pattern(regexp = REPOSITORY_PATTERN) String repository) {}

    record NewTargetKey(@NotBlank @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String key) {}

    @PostMapping
    ResponseEntity<ProjectCatalog.CreatedProject> create(@Valid @RequestBody NewProject request) {
        var created = catalog.create(request.slug(), request.name(), request.repository());
        return ResponseEntity.created(URI.create("/api/v1/projects/" + created.project().id()))
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @GetMapping
    ResponseEntity<List<ProjectCatalog.Project>> list(@RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset,
            @AuthenticationPrincipal AuthenticatedPrincipal principal) {
        if (principal == null || principal.role() == Role.ADMIN) {
            return PageResponse.of(catalog.list(limit + 1, offset), limit);
        }
        return PageResponse.of(catalog.listForUser(principal.userId(), limit + 1, offset), limit);
    }

    @GetMapping("/{projectId}")
    ProjectCatalog.Project get(@PathVariable UUID projectId) {
        return catalog.get(projectId);
    }

    @PostMapping("/{projectId}/ingestion-token")
    ResponseEntity<ProjectCatalog.RotatedToken> rotateToken(@PathVariable UUID projectId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.rotateToken(projectId));
    }

    @PostMapping("/{projectId}/services")
    @ResponseStatus(HttpStatus.CREATED)
    ProjectCatalog.TargetKey createService(@PathVariable UUID projectId, @Valid @RequestBody NewTargetKey request) {
        return catalog.registerService(projectId, request.key());
    }

    @GetMapping("/{projectId}/services")
    ResponseEntity<List<ProjectCatalog.TargetKey>> listServices(@PathVariable UUID projectId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return PageResponse.of(catalog.listServices(projectId, limit + 1, offset), limit);
    }

    @PostMapping("/{projectId}/environments")
    @ResponseStatus(HttpStatus.CREATED)
    ProjectCatalog.TargetKey createEnvironment(@PathVariable UUID projectId,
            @Valid @RequestBody NewTargetKey request) {
        return catalog.registerEnvironment(projectId, request.key());
    }

    @GetMapping("/{projectId}/environments")
    ResponseEntity<List<ProjectCatalog.TargetKey>> listEnvironments(@PathVariable UUID projectId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return PageResponse.of(catalog.listEnvironments(projectId, limit + 1, offset), limit);
    }
}

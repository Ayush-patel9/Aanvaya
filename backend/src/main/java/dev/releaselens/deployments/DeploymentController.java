package dev.releaselens.deployments;

import static dev.releaselens.catalog.ProjectCatalog.KEY_PATTERN;
import static dev.releaselens.catalog.ProjectCatalog.REPOSITORY_PATTERN;

import java.net.URI;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import dev.releaselens.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class DeploymentController {
    private final DeploymentHistory history;

    DeploymentController(DeploymentHistory history) {
        this.history = history;
    }

    record DeploymentReport(
            @NotBlank @Size(max = 150) @Pattern(regexp = REPOSITORY_PATTERN) String repository,
            @NotBlank @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String serviceKey,
            @NotBlank @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String environmentKey,
            @NotBlank @Size(max = 200) @Pattern(regexp = "[A-Za-z0-9._:/-]+") String externalDeploymentId,
            @NotBlank @Size(max = 150) @Pattern(regexp = "[^\\p{Cntrl}\\s]+") String version,
            @NotBlank @Pattern(regexp = "(?:[a-fA-F0-9]{40}|[a-fA-F0-9]{64})") String commitSha,
            @NotBlank @Size(max = 40) String deployedAt) {}

    @PostMapping("/api/v1/ingest/projects/{projectId}/deployments")
    ResponseEntity<DeploymentHistory.Deployment> register(@PathVariable UUID projectId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @Valid @RequestBody DeploymentReport report) {
        var registration = history.register(projectId, authorization, report);
        if (registration.created()) {
            URI location = URI.create("/api/v1/projects/" + projectId + "/deployments/" + registration.deployment().id());
            return ResponseEntity.created(location).body(registration.deployment());
        }
        return ResponseEntity.ok(registration.deployment());
    }

    @GetMapping("/api/v1/projects/{projectId}/deployments")
    ResponseEntity<List<DeploymentHistory.Deployment>> list(@PathVariable UUID projectId,
            @RequestParam(required = false) @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String serviceKey,
            @RequestParam(required = false) @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String environmentKey,
            @RequestParam(defaultValue = "") @Size(max = 150) String q,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return PageResponse.of(history.list(projectId, serviceKey, environmentKey, q.strip(), limit + 1, offset), limit);
    }

    @GetMapping("/api/v1/projects/{projectId}/deployments/{deploymentId}")
    DeploymentHistory.DeploymentDetail get(@PathVariable UUID projectId, @PathVariable UUID deploymentId) {
        return history.get(projectId, deploymentId);
    }

    @GetMapping("/api/v1/projects/{projectId}/deployments/activity")
    DeploymentHistory.Activity activity(@PathVariable UUID projectId,
            @RequestParam(defaultValue = "UTC") @Size(max = 64) String zone) {
        if (!ZoneId.getAvailableZoneIds().contains(zone)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide an IANA time zone");
        }
        return history.activity(projectId, ZoneId.of(zone));
    }
}

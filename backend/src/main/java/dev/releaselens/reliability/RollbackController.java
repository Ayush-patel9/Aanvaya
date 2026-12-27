package dev.releaselens.reliability;

import static dev.releaselens.catalog.ProjectCatalog.KEY_PATTERN;

import java.util.List;
import java.util.UUID;
import dev.releaselens.PageResponse;
import dev.releaselens.access.AuthenticatedPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}")
class RollbackController {
    private final AutoRollbackService rollbacks;

    RollbackController(AutoRollbackService rollbacks) {
        this.rollbacks = rollbacks;
    }

    record PolicyRequest(
            @NotBlank @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String serviceKey,
            @NotBlank @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String environmentKey,
            boolean enabled,
            @DecimalMin("0.0001") @DecimalMax("1.0") double maxErrorRate,
            @DecimalMin("1.0") @DecimalMax("60000.0") double maxP95LatencyMs,
            @Min(1) @Max(1440) int cooldownMinutes,
            @Size(max = 500) String webhookUrl) {
    }

    record EvaluateRollbackRequest(
            @DecimalMin("0.0") @DecimalMax("1.0") double observedErrorRate,
            @DecimalMin("0.0") @DecimalMax("600000.0") double observedP95LatencyMs) {
    }

    @PutMapping("/rollback-policies")
    AutoRollbackService.RollbackPolicy upsertPolicy(
            @PathVariable UUID projectId,
            @Valid @RequestBody PolicyRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal principal) {
        String updatedBy = principal == null ? "system" : principal.username();
        return rollbacks.upsertPolicy(
                projectId,
                request.serviceKey(),
                request.environmentKey(),
                request.enabled(),
                request.maxErrorRate(),
                request.maxP95LatencyMs(),
                request.cooldownMinutes(),
                request.webhookUrl(),
                updatedBy);
    }

    @GetMapping("/rollback-policies")
    List<AutoRollbackService.RollbackPolicy> listPolicies(@PathVariable UUID projectId) {
        return rollbacks.listPolicies(projectId);
    }

    @GetMapping("/rollback-events")
    ResponseEntity<List<AutoRollbackService.RollbackEvent>> listEvents(
            @PathVariable UUID projectId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return PageResponse.of(rollbacks.listEvents(projectId, limit + 1, offset), limit);
    }

    @PostMapping("/deployments/{deploymentId}/rollback/evaluate")
    AutoRollbackService.RollbackEvent evaluate(
            @PathVariable UUID projectId,
            @PathVariable UUID deploymentId,
            @Valid @RequestBody EvaluateRollbackRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal principal) {
        String triggeredBy = principal == null ? "system" : principal.username();
        return rollbacks.evaluateAndRollback(
                projectId, deploymentId,
                request.observedErrorRate(), request.observedP95LatencyMs(),
                triggeredBy);
    }
}

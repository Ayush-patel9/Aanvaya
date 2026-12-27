package dev.releaselens.scalability;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import dev.releaselens.PageResponse;
import dev.releaselens.access.AuthenticatedPrincipal;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs")
class BackgroundJobController {
    private final BackgroundJobService jobs;

    BackgroundJobController(BackgroundJobService jobs) {
        this.jobs = jobs;
    }

    record EnqueueJobRequest(
            @NotBlank @Size(max = 64) @Pattern(regexp = "^[A-Z0-9_]+$") String jobType,
            @Size(max = 128) @Pattern(regexp = "^[A-Za-z0-9._:-]+$") String deduplicationKey,
            Map<String, Object> payload,
            @Min(-10) @Max(10) Integer priority,
            @Min(1) @Max(20) Integer maxAttempts) {
    }

    @PostMapping
    ResponseEntity<BackgroundJobService.JobView> enqueue(
            @Valid @RequestBody EnqueueJobRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal principal) {
        int priority = request.priority() == null ? 0 : request.priority();
        int maxAttempts = request.maxAttempts() == null ? 3 : request.maxAttempts();
        String createdBy = principal == null ? "system" : principal.username();
        BackgroundJobService.JobView job = jobs.enqueue(
                request.jobType(), request.deduplicationKey(), request.payload(),
                priority, maxAttempts, createdBy);
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/jobs/" + job.id()))
                .body(job);
    }

    @GetMapping
    ResponseEntity<List<BackgroundJobService.JobView>> list(
            @RequestParam(required = false) @Pattern(regexp = "^(PENDING|RUNNING|COMPLETED|FAILED|DEAD_LETTER)$") String status,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) int offset) {
        return PageResponse.of(jobs.list(status, limit + 1, offset), limit);
    }

    @GetMapping("/stats")
    BackgroundJobService.QueueStats stats() {
        return jobs.stats();
    }

    @GetMapping("/{jobId}")
    BackgroundJobService.JobView get(@PathVariable UUID jobId) {
        return jobs.get(jobId);
    }

    @PostMapping("/{jobId}/retry")
    BackgroundJobService.JobView retry(@PathVariable UUID jobId) {
        return jobs.retry(jobId);
    }
}

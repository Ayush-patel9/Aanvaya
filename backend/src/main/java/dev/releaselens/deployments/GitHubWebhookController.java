package dev.releaselens.deployments;

import static dev.releaselens.catalog.ProjectCatalog.KEY_PATTERN;

import java.io.IOException;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
class GitHubWebhookController {
    private static final int MAX_BODY_BYTES = 1_048_576;

    private final GitHubWebhooks webhooks;
    private final DeploymentHistory history;
    private final ObjectMapper json;
    private final Validator validator;

    GitHubWebhookController(GitHubWebhooks webhooks, DeploymentHistory history, ObjectMapper json, Validator validator) {
        this.webhooks = webhooks;
        this.history = history;
        this.json = json;
        this.validator = validator;
    }

    record SetupRequest(@Positive long repositoryId,
            @NotBlank @Size(max = 63) @Pattern(regexp = KEY_PATTERN) String serviceKey) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Payload(Repository repository, Deployment deployment,
            @JsonProperty("deployment_status") DeploymentStatus status) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Repository(long id, @JsonProperty("full_name") String fullName) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Deployment(long id, String sha) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DeploymentStatus(String state, String environment, @JsonProperty("created_at") String createdAt) {}

    @PostMapping("/api/v1/projects/{projectId}/github-webhook")
    ResponseEntity<GitHubWebhooks.Setup> configure(@PathVariable UUID projectId, @Valid @RequestBody SetupRequest setup) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(webhooks.configure(projectId, setup.serviceKey(), setup.repositoryId()));
    }

    @PostMapping(path = "/api/v1/ingest/projects/{projectId}/github", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> receive(@PathVariable UUID projectId,
            @RequestHeader(value = "X-GitHub-Event", defaultValue = "") String event,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
            HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "GitHub webhook exceeds 1 MiB");
        }
        var binding = webhooks.authenticate(projectId, signature, body);
        if (!"deployment_status".equals(event)) {
            return ResponseEntity.noContent().build();
        }
        Payload payload = readPayload(body);
        if (payload.repository().id() != binding.repositoryId()
                || !binding.repository().equalsIgnoreCase(payload.repository().fullName())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "GitHub repository does not match this project");
        }
        if (!"success".equals(payload.status().state())) {
            return ResponseEntity.noContent().build();
        }

        var report = new DeploymentController.DeploymentReport(binding.repository(), binding.serviceKey(),
                payload.status().environment(), Long.toString(payload.deployment().id()),
                payload.deployment().sha(), payload.deployment().sha(), payload.status().createdAt());
        if (payload.deployment().id() <= 0 || !validator.validate(report).isEmpty()) {
            throw invalidPayload();
        }
        history.registerGitHubWebhook(projectId, report);
        return ResponseEntity.noContent().build();
    }

    private Payload readPayload(byte[] body) {
        try {
            Payload payload = json.readValue(body, Payload.class);
            if (payload != null && payload.repository() != null && payload.deployment() != null
                    && payload.status() != null && payload.status().state() != null) {
                return payload;
            }
        } catch (JacksonException exception) {
            throw invalidPayload();
        }
        throw invalidPayload();
    }

    private static ResponseStatusException invalidPayload() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid GitHub deployment status payload");
    }
}

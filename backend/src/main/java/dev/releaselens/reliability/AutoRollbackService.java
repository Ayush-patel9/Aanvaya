package dev.releaselens.reliability;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import dev.releaselens.resilience.CircuitBreaker;
import dev.releaselens.resilience.CircuitBreakerRegistry;
import dev.releaselens.resilience.CircuitOpenException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
public class AutoRollbackService {
    private static final Logger LOG = LoggerFactory.getLogger(AutoRollbackService.class);
    private static final Duration WEBHOOK_TIMEOUT = Duration.ofSeconds(5);

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final CircuitBreakerRegistry breakers;
    private final String signingKey;
    private final HttpClient httpClient;

    public AutoRollbackService(
            JdbcClient jdbc,
            ObjectMapper json,
            CircuitBreakerRegistry breakers,
            @Value("${releaselens.reliability.rollback-signing-key:}") String signingKey) {
        this.jdbc = jdbc;
        this.json = json;
        this.breakers = breakers;
        this.signingKey = signingKey == null ? "" : signingKey;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    public record RollbackPolicy(
            UUID projectId,
            String serviceKey,
            String environmentKey,
            boolean enabled,
            double maxErrorRate,
            double maxP95LatencyMs,
            int cooldownMinutes,
            String webhookUrl,
            String updatedBy,
            OffsetDateTime updatedAt) {
    }

    public record RollbackEvent(
            UUID id,
            UUID projectId,
            UUID deploymentId,
            UUID targetDeploymentId,
            String serviceKey,
            String environmentKey,
            String status,
            String reason,
            Double observedErrorRate,
            Double observedP95LatencyMs,
            String triggeredBy,
            OffsetDateTime triggeredAt) {
    }

    private record DeploymentRef(UUID id, String serviceKey, String environmentKey, OffsetDateTime deployedAt) {
    }

    public RollbackPolicy upsertPolicy(UUID projectId, String serviceKey, String environmentKey,
            boolean enabled, double maxErrorRate, double maxP95LatencyMs, int cooldownMinutes,
            String webhookUrl, String updatedBy) {
        validateWebhookUrl(webhookUrl);
        return jdbc.sql("""
                INSERT INTO rollback_policies (
                    project_id, service_key, environment_key, enabled,
                    max_error_rate, max_p95_latency_ms, cooldown_minutes,
                    webhook_url, updated_by, updated_at
                )
                VALUES (
                    :projectId, :serviceKey, :environmentKey, :enabled,
                    :maxErrorRate, :maxP95LatencyMs, :cooldownMinutes,
                    :webhookUrl, :updatedBy, now()
                )
                ON CONFLICT (project_id, service_key, environment_key) DO UPDATE SET
                    enabled = EXCLUDED.enabled,
                    max_error_rate = EXCLUDED.max_error_rate,
                    max_p95_latency_ms = EXCLUDED.max_p95_latency_ms,
                    cooldown_minutes = EXCLUDED.cooldown_minutes,
                    webhook_url = EXCLUDED.webhook_url,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING project_id, service_key, environment_key, enabled,
                          max_error_rate, max_p95_latency_ms, cooldown_minutes,
                          webhook_url, updated_by, updated_at
                """)
                .param("projectId", projectId)
                .param("serviceKey", serviceKey)
                .param("environmentKey", environmentKey)
                .param("enabled", enabled)
                .param("maxErrorRate", maxErrorRate)
                .param("maxP95LatencyMs", maxP95LatencyMs)
                .param("cooldownMinutes", cooldownMinutes)
                .param("webhookUrl", webhookUrl == null || webhookUrl.isBlank() ? null : webhookUrl.strip())
                .param("updatedBy", updatedBy)
                .query(RollbackPolicy.class)
                .single();
    }

    public List<RollbackPolicy> listPolicies(UUID projectId) {
        return jdbc.sql("""
                SELECT project_id, service_key, environment_key, enabled,
                       max_error_rate, max_p95_latency_ms, cooldown_minutes,
                       webhook_url, updated_by, updated_at
                FROM rollback_policies
                WHERE project_id = :projectId
                ORDER BY service_key, environment_key
                """)
                .param("projectId", projectId)
                .query(RollbackPolicy.class)
                .list();
    }

    public List<RollbackEvent> listEvents(UUID projectId, int limit, int offset) {
        return jdbc.sql("""
                SELECT id, project_id, deployment_id, target_deployment_id,
                       service_key, environment_key, status, reason,
                       observed_error_rate, observed_p95_latency_ms,
                       triggered_by, triggered_at
                FROM rollback_events
                WHERE project_id = :projectId
                ORDER BY triggered_at DESC
                LIMIT :limit OFFSET :offset
                """)
                .param("projectId", projectId)
                .param("limit", limit)
                .param("offset", offset)
                .query(RollbackEvent.class)
                .list();
    }

    public RollbackEvent evaluateAndRollback(UUID projectId, UUID deploymentId,
            double observedErrorRate, double observedP95LatencyMs, String triggeredBy) {
        DeploymentRef deployment = jdbc.sql("""
                SELECT id, service_key, environment_key, deployed_at
                FROM deployments
                WHERE id = :deploymentId AND project_id = :projectId
                """)
                .param("deploymentId", deploymentId)
                .param("projectId", projectId)
                .query(DeploymentRef.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Deployment not found"));

        RollbackPolicy policy = jdbc.sql("""
                SELECT project_id, service_key, environment_key, enabled,
                       max_error_rate, max_p95_latency_ms, cooldown_minutes,
                       webhook_url, updated_by, updated_at
                FROM rollback_policies
                WHERE project_id = :projectId AND service_key = :serviceKey AND environment_key = :environmentKey
                """)
                .param("projectId", projectId)
                .param("serviceKey", deployment.serviceKey())
                .param("environmentKey", deployment.environmentKey())
                .query(RollbackPolicy.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "No rollback policy configured for this service and environment"));

        if (!policy.enabled()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Rollback policy is disabled");
        }

        boolean errorBreach = observedErrorRate > policy.maxErrorRate();
        boolean latencyBreach = observedP95LatencyMs > policy.maxP95LatencyMs();
        if (!errorBreach && !latencyBreach) {
            return recordEvent(projectId, deployment, null, "HEALTHY",
                    "Deployment within error-rate and p95 latency thresholds",
                    observedErrorRate, observedP95LatencyMs, triggeredBy);
        }

        String reason = buildBreachReason(errorBreach, latencyBreach,
                observedErrorRate, policy.maxErrorRate(),
                observedP95LatencyMs, policy.maxP95LatencyMs());

        boolean inCooldown = jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM rollback_events
                    WHERE project_id = :projectId
                      AND service_key = :serviceKey
                      AND environment_key = :environmentKey
                      AND status IN ('TRIGGERED', 'WEBHOOK_SENT')
                      AND triggered_at > now() - :cooldown * interval '1 minute'
                )
                """)
                .param("projectId", projectId)
                .param("serviceKey", deployment.serviceKey())
                .param("environmentKey", deployment.environmentKey())
                .param("cooldown", policy.cooldownMinutes())
                .query(Boolean.class)
                .single();
        if (inCooldown) {
            return recordEvent(projectId, deployment, null, "SKIPPED_COOLDOWN",
                    reason + " (skipped due to active cooldown window)",
                    observedErrorRate, observedP95LatencyMs, triggeredBy);
        }

        Optional<UUID> baselineId = jdbc.sql("""
                SELECT id FROM deployments
                WHERE project_id = :projectId
                  AND service_key = :serviceKey
                  AND environment_key = :environmentKey
                  AND id <> :deploymentId
                  AND deployed_at <= :deployedAt
                ORDER BY deployed_at DESC, id DESC
                LIMIT 1
                """)
                .param("projectId", projectId)
                .param("serviceKey", deployment.serviceKey())
                .param("environmentKey", deployment.environmentKey())
                .param("deploymentId", deployment.id())
                .param("deployedAt", deployment.deployedAt())
                .query(UUID.class)
                .optional();

        if (baselineId.isEmpty()) {
            return recordEvent(projectId, deployment, null, "SKIPPED_NO_BASELINE",
                    reason + " (no previous deployment found to roll back to)",
                    observedErrorRate, observedP95LatencyMs, triggeredBy);
        }

        String status = "TRIGGERED";
        if (policy.webhookUrl() != null && !policy.webhookUrl().isBlank()) {
            boolean sent = dispatchWebhook(policy.webhookUrl(), projectId, deployment, baselineId.get(),
                    reason, observedErrorRate, observedP95LatencyMs);
            status = sent ? "WEBHOOK_SENT" : "WEBHOOK_FAILED";
        }
        return recordEvent(projectId, deployment, baselineId.get(), status,
                reason, observedErrorRate, observedP95LatencyMs, triggeredBy);
    }

    private RollbackEvent recordEvent(UUID projectId, DeploymentRef deployment, UUID targetDeploymentId,
            String status, String reason, double errorRate, double p95Ms, String triggeredBy) {
        RollbackEvent event = jdbc.sql("""
                INSERT INTO rollback_events (
                    project_id, deployment_id, target_deployment_id,
                    service_key, environment_key, status, reason,
                    observed_error_rate, observed_p95_latency_ms, triggered_by
                )
                VALUES (
                    :projectId, :deploymentId, :targetDeploymentId,
                    :serviceKey, :environmentKey, :status, :reason,
                    :errorRate, :p95Ms, :triggeredBy
                )
                RETURNING id, project_id, deployment_id, target_deployment_id,
                          service_key, environment_key, status, reason,
                          observed_error_rate, observed_p95_latency_ms,
                          triggered_by, triggered_at
                """)
                .param("projectId", projectId)
                .param("deploymentId", deployment.id())
                .param("targetDeploymentId", targetDeploymentId)
                .param("serviceKey", deployment.serviceKey())
                .param("environmentKey", deployment.environmentKey())
                .param("status", status)
                .param("reason", reason)
                .param("errorRate", errorRate)
                .param("p95Ms", p95Ms)
                .param("triggeredBy", triggeredBy)
                .query(RollbackEvent.class)
                .single();
        LOG.warn("rollback_event status={} projectId={} service={} env={} deploymentId={} targetDeploymentId={} reason=\"{}\"",
                status, projectId, deployment.serviceKey(), deployment.environmentKey(),
                deployment.id(), targetDeploymentId, reason);
        return event;
    }

    private boolean dispatchWebhook(String webhookUrl, UUID projectId, DeploymentRef deployment,
            UUID targetDeploymentId, String reason, double errorRate, double p95Ms) {
        CircuitBreaker breaker = breakers.get("rollback-webhook");
        try {
            breaker.beforeCall();
        } catch (CircuitOpenException open) {
            LOG.warn("Rollback webhook skipped: {}", open.getMessage());
            return false;
        }
        try {
            String body = json.writeValueAsString(Map.of(
                    "event", "deployment.rollback.triggered",
                    "projectId", projectId,
                    "deploymentId", deployment.id(),
                    "targetDeploymentId", targetDeploymentId,
                    "serviceKey", deployment.serviceKey(),
                    "environmentKey", deployment.environmentKey(),
                    "reason", reason,
                    "observedErrorRate", errorRate,
                    "observedP95LatencyMs", p95Ms));

            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(webhookUrl))
                    .timeout(WEBHOOK_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (!signingKey.isBlank()) {
                builder.header("X-Aanvaya-Signature", "sha256=" + hmacSha256(body, signingKey));
            }
            HttpResponse<Void> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                breaker.recordSuccess();
                return true;
            }
            if (response.statusCode() >= 500) {
                breaker.recordFailure();
            }
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            breaker.recordFailure();
            return false;
        } catch (Exception failure) {
            breaker.recordFailure();
            LOG.warn("Rollback webhook failed for {}: {}", webhookUrl, failure.getMessage());
            return false;
        }
    }

    static String buildBreachReason(boolean errorBreach, boolean latencyBreach,
            double observedError, double maxError, double observedP95, double maxP95) {
        if (errorBreach && latencyBreach) {
            return String.format("Error rate %.4f exceeded %.4f and p95 latency %.1fms exceeded %.1fms",
                    observedError, maxError, observedP95, maxP95);
        }
        if (errorBreach) {
            return String.format("Error rate %.4f exceeded threshold %.4f", observedError, maxError);
        }
        return String.format("p95 latency %.1fms exceeded threshold %.1fms", observedP95, maxP95);
    }

    private static void validateWebhookUrl(String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid webhook URL");
        }
        if ((!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Rollback webhook URL must be an HTTP or HTTPS URL without credentials");
        }
    }

    private static String hmacSha256(String body, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}

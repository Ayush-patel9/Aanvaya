package dev.releaselens.pipeline;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "telemetry")
class DeploymentListener {
    private static final Logger LOG = LoggerFactory.getLogger(DeploymentListener.class);
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final int windowSeconds;
    private final int evidenceDelaySeconds;

    DeploymentListener(JdbcClient jdbc, ObjectMapper json,
            @Value("${releaselens.pipeline.window-seconds}") int windowSeconds,
            @Value("${releaselens.pipeline.scrape-delay-seconds}") int scrapeDelaySeconds) {
        if (windowSeconds < 60 || windowSeconds > 3600 || scrapeDelaySeconds < 0 || scrapeDelaySeconds > 300) {
            throw new IllegalArgumentException("Use a 60–3600 second window and a 0–300 second scrape delay");
        }
        this.jdbc = jdbc;
        this.json = json;
        this.windowSeconds = windowSeconds;
        this.evidenceDelaySeconds = windowSeconds + scrapeDelaySeconds;
    }

    @KafkaListener(topics = "${releaselens.pipeline.topic}", groupId = "${releaselens.pipeline.group}")
    void onDeployment(String value) {
        if (value == null) {
            return;
        }
        UUID deploymentId;
        try {
            var event = json.readTree(value);
            if (!"deployment.recorded".equals(event.path("eventType").asString(""))
                    || event.path("schemaVersion").asInt(0) != 1) {
                LOG.warn("Ignoring unsupported event on the deployment topic");
                return;
            }
            deploymentId = UUID.fromString(event.path("eventId").asString(""));
            if (!deploymentId.equals(UUID.fromString(event.path("deployment").path("id").asString("")))) {
                LOG.warn("Ignoring deployment event with mismatched IDs");
                return;
            }
        } catch (JacksonException | IllegalArgumentException invalid) {
            LOG.warn("Ignoring malformed event on the deployment topic");
            return;
        }

        jdbc.sql("""
                WITH created AS (
                    INSERT INTO pipeline_runs (deployment_id, baseline_deployment_id)
                    SELECT d.id, (
                        SELECT b.id FROM deployments b
                        WHERE b.project_id = d.project_id AND b.service_key = d.service_key
                          AND b.environment_key = d.environment_key AND b.deployed_at < d.deployed_at
                        ORDER BY b.deployed_at DESC, b.id DESC LIMIT 1
                    )
                    FROM deployments d WHERE d.id = :id
                    ON CONFLICT DO NOTHING
                    RETURNING deployment_id, baseline_deployment_id
                )
                INSERT INTO pipeline_evidence (deployment_id, kind, window_seconds, available_at)
                SELECT c.deployment_id, task.kind, :window,
                       CASE WHEN task.kind = 'dependencies'
                           OR (task.kind IN ('telemetry', 'regression') AND c.baseline_deployment_id IS NOT NULL)
                           THEN d.deployed_at + :delay * interval '1 second'
                           ELSE now()
                       END
                FROM created c JOIN deployments d ON d.id = c.deployment_id
                CROSS JOIN (VALUES ('telemetry'), ('changes'), ('regression'), ('rca'), ('dependencies')) task(kind)
                """)
                .param("id", deploymentId)
                .param("window", windowSeconds)
                .param("delay", evidenceDelaySeconds)
                .update();
    }
}

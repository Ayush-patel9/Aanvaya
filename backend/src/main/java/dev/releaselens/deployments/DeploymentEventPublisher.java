package dev.releaselens.deployments;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "releaselens.kafka.enabled", havingValue = "true")
class DeploymentEventPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(DeploymentEventPublisher.class);
    private static final int MAX_EVENTS_PER_POLL = 50;

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final String topic;

    DeploymentEventPublisher(JdbcClient jdbc, TransactionTemplate transactions, KafkaTemplate<String, String> kafka,
            ObjectMapper json, @Value("${releaselens.kafka.deployments-topic}") String topic) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.kafka = kafka;
        this.json = json;
        this.topic = topic;
    }

    record DeploymentRecorded(UUID eventId, String eventType, int schemaVersion, OffsetDateTime occurredAt,
            DeploymentHistory.Deployment deployment) {}

    @Scheduled(fixedDelayString = "${releaselens.kafka.poll-delay}")
    void publishPending() {
        try {
            for (int index = 0; index < MAX_EVENTS_PER_POLL; index++) {
                if (!Boolean.TRUE.equals(transactions.execute(status -> publishOne()))) {
                    return;
                }
            }
        } catch (RuntimeException failure) {
            LOG.warn("Deployment event publication failed and will retry", failure);
        }
    }

    private boolean publishOne() {
        Optional<DeploymentHistory.Deployment> pending = jdbc.sql("""
                SELECT d.* FROM deployment_outbox o
                JOIN deployments d ON d.id = o.deployment_id
                WHERE o.published_at IS NULL
                ORDER BY o.sequence_number
                LIMIT 1
                FOR UPDATE OF o SKIP LOCKED
                """)
                .query(DeploymentHistory.Deployment.class)
                .optional();
        if (pending.isEmpty()) {
            return false;
        }

        DeploymentHistory.Deployment deployment = pending.orElseThrow();
        var event = new DeploymentRecorded(deployment.id(), "deployment.recorded", 1,
                deployment.receivedAt(), deployment);
        String key = deployment.projectId() + "/" + deployment.serviceKey() + "/" + deployment.environmentKey();
        send(key, event);
        jdbc.sql("UPDATE deployment_outbox SET published_at = clock_timestamp() WHERE deployment_id = :id")
                .param("id", event.eventId())
                .update();
        return true;
    }

    private void send(String key, DeploymentRecorded event) {
        try {
            kafka.send(topic, key, json.writeValueAsString(event)).get(12, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting Kafka acknowledgement", interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("Kafka did not acknowledge deployment event " + event.eventId(), failure);
        }
    }
}

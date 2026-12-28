package dev.releaselens.deployments;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

class OutboxRetryIntegrationTest {

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void retriesAfterBrokerFailureDeliversOnRecoveryAndNeverDuplicates() {
        UUID projectId = UUID.randomUUID();
        UUID deploymentId = UUID.randomUUID();
        var deployment = new DeploymentHistory.Deployment(
                deploymentId,
                projectId,
                "checkout",
                "production",
                "github_actions",
                "run-42",
                "v2.4.0",
                "a".repeat(40),
                OffsetDateTime.of(2026, 12, 28, 6, 0, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 28, 6, 0, 5, 0, ZoneOffset.UTC));

        AtomicBoolean published = new AtomicBoolean(false);

        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec selectSpec = mock(JdbcClient.StatementSpec.class);
        JdbcClient.MappedQuerySpec<DeploymentHistory.Deployment> mappedSpec = mock(JdbcClient.MappedQuerySpec.class);
        JdbcClient.StatementSpec updateSpec = mock(JdbcClient.StatementSpec.class);

        when(jdbc.sql(contains("FROM deployment_outbox"))).thenReturn(selectSpec);
        when(selectSpec.query(DeploymentHistory.Deployment.class)).thenReturn(mappedSpec);
        when(mappedSpec.optional()).thenAnswer(inv -> published.get() ? Optional.empty() : Optional.of(deployment));

        when(jdbc.sql(contains("UPDATE deployment_outbox SET published_at"))).thenReturn(updateSpec);
        when(updateSpec.param(anyString(), any())).thenReturn(updateSpec);
        when(updateSpec.update()).thenAnswer(inv -> {
            published.set(true);
            return 1;
        });

        TransactionTemplate transactions = mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(inv -> {
            TransactionCallback<Boolean> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });

        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        CompletableFuture<SendResult<String, String>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Kafka broker unavailable"));
        CompletableFuture<SendResult<String, String>> okFuture = CompletableFuture.completedFuture(null);

        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(failedFuture)
                .thenReturn(okFuture);

        var publisher = new DeploymentEventPublisher(
                jdbc, transactions, kafka, new ObjectMapper(), "releaselens.deployments.v1");

        // 1. Broker failure: publish fails cleanly, row stays unpublished for retry.
        publisher.publishPending();
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        verify(updateSpec, never()).update();

        // 2. Recovery: next poll delivers the event and marks published_at once.
        publisher.publishPending();
        verify(kafka, times(2)).send(anyString(), anyString(), anyString());
        verify(updateSpec, times(1)).update();

        // 3. Repeat poll after acknowledgement: no duplicate event is sent.
        publisher.publishPending();
        verify(kafka, times(2)).send(anyString(), anyString(), anyString());
        verify(updateSpec, times(1)).update();
    }
}

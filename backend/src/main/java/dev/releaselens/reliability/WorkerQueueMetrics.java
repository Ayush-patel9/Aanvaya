package dev.releaselens.reliability;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class WorkerQueueMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(WorkerQueueMetrics.class);
    static final List<String> WORKER_KINDS = List.of("telemetry", "changes", "regression", "rca", "dependencies");

    private final JdbcClient jdbc;
    private final Map<String, AtomicLong> pendingByKind = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> oldestLagByKind = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> failuresByKind = new ConcurrentHashMap<>();
    private final AtomicLong outboxPending = new AtomicLong(0);
    private final AtomicLong outboxOldestLagSeconds = new AtomicLong(0);
    private final AtomicLong backgroundJobsPending = new AtomicLong(0);
    private final AtomicLong backgroundJobsDeadLetter = new AtomicLong(0);

    public WorkerQueueMetrics(JdbcClient jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        for (String kind : WORKER_KINDS) {
            AtomicLong pending = pendingByKind.computeIfAbsent(kind, ignored -> new AtomicLong(0));
            AtomicLong lag = oldestLagByKind.computeIfAbsent(kind, ignored -> new AtomicLong(0));
            AtomicLong failures = failuresByKind.computeIfAbsent(kind, ignored -> new AtomicLong(0));
            Gauge.builder("aanvaya.worker.queue.pending", pending, AtomicLong::get)
                    .tag("kind", kind)
                    .description("Pending pipeline evidence jobs awaiting worker execution")
                    .register(registry);
            Gauge.builder("aanvaya.worker.queue.oldest.lag.seconds", lag, AtomicLong::get)
                    .tag("kind", kind)
                    .description("Age in seconds of the oldest pending pipeline evidence job")
                    .register(registry);
            Gauge.builder("aanvaya.worker.queue.failures", failures, AtomicLong::get)
                    .tag("kind", kind)
                    .description("Pipeline evidence jobs with recorded processing errors")
                    .register(registry);
        }
        Gauge.builder("aanvaya.outbox.pending", outboxPending, AtomicLong::get)
                .description("Unpublished deployment outbox events")
                .register(registry);
        Gauge.builder("aanvaya.outbox.oldest.lag.seconds", outboxOldestLagSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest unpublished deployment outbox event")
                .register(registry);
        Gauge.builder("aanvaya.background.jobs.pending", backgroundJobsPending, AtomicLong::get)
                .description("Pending background jobs")
                .register(registry);
        Gauge.builder("aanvaya.background.jobs.dead.letter", backgroundJobsDeadLetter, AtomicLong::get)
                .description("Background jobs in DEAD_LETTER state")
                .register(registry);
    }

    private record KindStats(String kind, long pending, long oldestLagSeconds, long failures) {
    }

    private record OutboxStats(long pending, long oldestLagSeconds) {
    }

    private record JobStats(long pending, long deadLetter) {
    }

    @Scheduled(fixedDelayString = "${releaselens.reliability.queue-metrics-poll-delay:15s}", initialDelayString = "10s")
    public void refresh() {
        try {
            for (String kind : WORKER_KINDS) {
                pendingByKind.get(kind).set(0);
                oldestLagByKind.get(kind).set(0);
                failuresByKind.get(kind).set(0);
            }
            List<KindStats> rows = jdbc.sql("""
                    SELECT kind,
                           COUNT(*) FILTER (WHERE result IS NULL) AS pending,
                           COALESCE(MAX(EXTRACT(EPOCH FROM (now() - available_at)))
                               FILTER (WHERE result IS NULL AND available_at <= now()), 0)::bigint AS oldest_lag_seconds,
                           COUNT(*) FILTER (WHERE last_error IS NOT NULL) AS failures
                    FROM pipeline_evidence
                    GROUP BY kind
                    """)
                    .query(KindStats.class)
                    .list();
            for (KindStats row : rows) {
                pendingByKind.computeIfAbsent(row.kind(), ignored -> new AtomicLong(0)).set(row.pending());
                oldestLagByKind.computeIfAbsent(row.kind(), ignored -> new AtomicLong(0)).set(row.oldestLagSeconds());
                failuresByKind.computeIfAbsent(row.kind(), ignored -> new AtomicLong(0)).set(row.failures());
            }

            OutboxStats outbox = jdbc.sql("""
                    SELECT COUNT(*) AS pending,
                           COALESCE(MAX(EXTRACT(EPOCH FROM (now() - d.received_at))), 0)::bigint AS oldest_lag_seconds
                    FROM deployment_outbox o
                    JOIN deployments d ON d.id = o.deployment_id
                    WHERE o.published_at IS NULL
                    """)
                    .query(OutboxStats.class)
                    .single();
            outboxPending.set(outbox.pending());
            outboxOldestLagSeconds.set(outbox.oldestLagSeconds());

            JobStats jobs = jdbc.sql("""
                    SELECT COUNT(*) FILTER (WHERE status = 'PENDING') AS pending,
                           COUNT(*) FILTER (WHERE status = 'DEAD_LETTER') AS dead_letter
                    FROM background_jobs
                    """)
                    .query(JobStats.class)
                    .single();
            backgroundJobsPending.set(jobs.pending());
            backgroundJobsDeadLetter.set(jobs.deadLetter());
        } catch (RuntimeException failure) {
            LOG.debug("Skipping worker queue metrics refresh: {}", failure.getMessage());
        }
    }
}

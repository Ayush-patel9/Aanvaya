package dev.releaselens.scalability;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
public class BackgroundJobService {
    private static final Logger LOG = LoggerFactory.getLogger(BackgroundJobService.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final String instanceId;
    private final boolean enabled;
    private final int leaseSeconds;
    private final int batchSize;
    private final Map<String, Function<JobView, Map<String, Object>>> handlers = new ConcurrentHashMap<>();

    public BackgroundJobService(
            JdbcClient jdbc,
            TransactionTemplate transactions,
            ObjectMapper json,
            @Value("${releaselens.scalability.instance-id:api-local}") String instanceId,
            @Value("${releaselens.scalability.job-queue.enabled:true}") boolean enabled,
            @Value("${releaselens.scalability.job-queue.lease-seconds:30}") int leaseSeconds,
            @Value("${releaselens.scalability.job-queue.batch-size:10}") int batchSize) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
        this.instanceId = instanceId;
        this.enabled = enabled;
        this.leaseSeconds = leaseSeconds;
        this.batchSize = batchSize;
        registerHandler("NOOP_ECHO", job -> Map.of("echo", job.payload(), "processedBy", instanceId));
    }

    public record JobView(
            UUID id,
            String jobType,
            String deduplicationKey,
            String payload,
            String status,
            int priority,
            int attempts,
            int maxAttempts,
            OffsetDateTime nextRunAt,
            String lockedBy,
            OffsetDateTime lockedUntil,
            String lastError,
            String result,
            String createdBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            OffsetDateTime completedAt) {
    }

    public record QueueStats(long pending, long running, long completed, long failed, long deadLetter) {
    }

    public void registerHandler(String jobType, Function<JobView, Map<String, Object>> handler) {
        handlers.put(jobType, handler);
    }

    public JobView enqueue(String jobType, String deduplicationKey, Object payload,
            int priority, int maxAttempts, String createdBy) {
        String serialized = json.writeValueAsString(payload == null ? Map.of() : payload);
        Optional<JobView> inserted = jdbc.sql("""
                INSERT INTO background_jobs (
                    job_type, deduplication_key, payload, priority, max_attempts, created_by
                )
                VALUES (:jobType, :dedupKey, CAST(:payload AS jsonb), :priority, :maxAttempts, :createdBy)
                ON CONFLICT (job_type, deduplication_key)
                    WHERE deduplication_key IS NOT NULL AND status IN ('PENDING', 'RUNNING')
                DO NOTHING
                RETURNING id, job_type, deduplication_key, payload::text AS payload, status,
                          priority, attempts, max_attempts, next_run_at, locked_by, locked_until,
                          last_error, result::text AS result, created_by, created_at, updated_at, completed_at
                """)
                .param("jobType", jobType)
                .param("dedupKey", deduplicationKey)
                .param("payload", serialized)
                .param("priority", priority)
                .param("maxAttempts", maxAttempts)
                .param("createdBy", createdBy)
                .query(JobView.class)
                .optional();
        if (inserted.isPresent()) {
            return inserted.get();
        }
        return jdbc.sql("""
                SELECT id, job_type, deduplication_key, payload::text AS payload, status,
                       priority, attempts, max_attempts, next_run_at, locked_by, locked_until,
                       last_error, result::text AS result, created_by, created_at, updated_at, completed_at
                FROM background_jobs
                WHERE job_type = :jobType AND deduplication_key = :dedupKey
                  AND status IN ('PENDING', 'RUNNING')
                LIMIT 1
                """)
                .param("jobType", jobType)
                .param("dedupKey", deduplicationKey)
                .query(JobView.class)
                .single();
    }

    public List<JobView> list(String status, int limit, int offset) {
        if (status != null && !status.isBlank()) {
            return jdbc.sql("""
                    SELECT id, job_type, deduplication_key, payload::text AS payload, status,
                           priority, attempts, max_attempts, next_run_at, locked_by, locked_until,
                           last_error, result::text AS result, created_by, created_at, updated_at, completed_at
                    FROM background_jobs
                    WHERE status = :status
                    ORDER BY created_at DESC
                    LIMIT :limit OFFSET :offset
                    """)
                    .param("status", status)
                    .param("limit", limit)
                    .param("offset", offset)
                    .query(JobView.class)
                    .list();
        }
        return jdbc.sql("""
                SELECT id, job_type, deduplication_key, payload::text AS payload, status,
                       priority, attempts, max_attempts, next_run_at, locked_by, locked_until,
                       last_error, result::text AS result, created_by, created_at, updated_at, completed_at
                FROM background_jobs
                ORDER BY created_at DESC
                LIMIT :limit OFFSET :offset
                """)
                .param("limit", limit)
                .param("offset", offset)
                .query(JobView.class)
                .list();
    }

    public JobView get(UUID jobId) {
        return jdbc.sql("""
                SELECT id, job_type, deduplication_key, payload::text AS payload, status,
                       priority, attempts, max_attempts, next_run_at, locked_by, locked_until,
                       last_error, result::text AS result, created_by, created_at, updated_at, completed_at
                FROM background_jobs
                WHERE id = :id
                """)
                .param("id", jobId)
                .query(JobView.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Job not found"));
    }

    public JobView retry(UUID jobId) {
        return jdbc.sql("""
                UPDATE background_jobs
                SET status = 'PENDING',
                    attempts = 0,
                    next_run_at = now(),
                    locked_by = NULL,
                    locked_until = NULL,
                    last_error = NULL,
                    updated_at = now()
                WHERE id = :id AND status IN ('FAILED', 'DEAD_LETTER')
                RETURNING id, job_type, deduplication_key, payload::text AS payload, status,
                          priority, attempts, max_attempts, next_run_at, locked_by, locked_until,
                          last_error, result::text AS result, created_by, created_at, updated_at, completed_at
                """)
                .param("id", jobId)
                .query(JobView.class)
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "Job not found or not in a retryable state"));
    }

    public QueueStats stats() {
        return jdbc.sql("""
                SELECT
                    COUNT(*) FILTER (WHERE status = 'PENDING') AS pending,
                    COUNT(*) FILTER (WHERE status = 'RUNNING') AS running,
                    COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed,
                    COUNT(*) FILTER (WHERE status = 'FAILED') AS failed,
                    COUNT(*) FILTER (WHERE status = 'DEAD_LETTER') AS dead_letter
                FROM background_jobs
                """)
                .query(QueueStats.class)
                .single();
    }

    @Scheduled(fixedDelayString = "${releaselens.scalability.job-queue.poll-delay:2s}")
    void poll() {
        if (!enabled) return;
        try {
            for (int i = 0; i < batchSize; i++) {
                Optional<JobView> claimed = transactions.execute(status -> claimNext());
                if (claimed == null || claimed.isEmpty()) {
                    return;
                }
                executeClaimed(claimed.get());
            }
        } catch (RuntimeException failure) {
            LOG.warn("Background job poll failed on instance {}", instanceId, failure);
        }
    }

    Optional<JobView> claimNext() {
        return jdbc.sql("""
                WITH next_job AS (
                    SELECT id
                    FROM background_jobs
                    WHERE (status = 'PENDING' AND next_run_at <= now())
                       OR (status = 'RUNNING' AND locked_until <= now())
                    ORDER BY priority DESC, next_run_at ASC, created_at ASC
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE background_jobs j
                SET status = 'RUNNING',
                    attempts = j.attempts + 1,
                    locked_by = :instanceId,
                    locked_until = now() + :leaseSeconds * interval '1 second',
                    updated_at = now()
                FROM next_job
                WHERE j.id = next_job.id
                RETURNING j.id, j.job_type, j.deduplication_key, j.payload::text AS payload, j.status,
                          j.priority, j.attempts, j.max_attempts, j.next_run_at, j.locked_by, j.locked_until,
                          j.last_error, j.result::text AS result, j.created_by, j.created_at, j.updated_at, j.completed_at
                """)
                .param("instanceId", instanceId)
                .param("leaseSeconds", leaseSeconds)
                .query(JobView.class)
                .optional();
    }

    private void executeClaimed(JobView job) {
        Function<JobView, Map<String, Object>> handler = handlers.get(job.jobType());
        if (handler == null) {
            markFailed(job, "No handler registered for job type " + job.jobType(), true);
            return;
        }
        try {
            Map<String, Object> result = handler.apply(job);
            jdbc.sql("""
                    UPDATE background_jobs
                    SET status = 'COMPLETED',
                        result = CAST(:result AS jsonb),
                        locked_by = NULL,
                        locked_until = NULL,
                        completed_at = clock_timestamp(),
                        updated_at = clock_timestamp()
                    WHERE id = :id
                    """)
                    .param("result", json.writeValueAsString(result == null ? Map.of() : result))
                    .param("id", job.id())
                    .update();
        } catch (RuntimeException failure) {
            markFailed(job, failure.getMessage(), false);
        }
    }

    private void markFailed(JobView job, String reason, boolean forceDeadLetter) {
        boolean exhausted = forceDeadLetter || job.attempts() >= job.maxAttempts();
        String nextStatus = exhausted ? "DEAD_LETTER" : "PENDING";
        long backoffSeconds = Math.min(300L, 5L * (1L << Math.min(job.attempts(), 6)));
        jdbc.sql("""
                UPDATE background_jobs
                SET status = :status,
                    next_run_at = now() + :delay * interval '1 second',
                    locked_by = NULL,
                    locked_until = NULL,
                    last_error = :error,
                    updated_at = now()
                WHERE id = :id
                """)
                .param("status", nextStatus)
                .param("delay", backoffSeconds)
                .param("error", reason == null ? "Unknown error" : reason)
                .param("id", job.id())
                .update();
    }
}

package dev.releaselens.scalability;

import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class IdempotencyService {
    private final JdbcClient jdbc;
    private final long ttlHours;

    public IdempotencyService(
            JdbcClient jdbc,
            @Value("${releaselens.scalability.idempotency.ttl-hours:24}") long ttlHours) {
        this.jdbc = jdbc;
        this.ttlHours = ttlHours;
    }

    public sealed interface ClaimResult permits ClaimResult.Proceed, ClaimResult.Replay,
            ClaimResult.PayloadMismatch, ClaimResult.InProgress {
        record Proceed() implements ClaimResult {}
        record Replay(int status, String contentType, byte[] body) implements ClaimResult {}
        record PayloadMismatch() implements ClaimResult {}
        record InProgress() implements ClaimResult {}
    }

    private record StoredRow(
            byte[] requestHash,
            String state,
            Integer responseStatus,
            String responseContentType,
            byte[] responseBody) {
    }

    public ClaimResult claim(String principalKey, String method, String path, String key, byte[] requestHash) {
        jdbc.sql("""
                DELETE FROM idempotency_keys
                WHERE principal_key = :principal AND http_method = :method
                  AND request_path = :path AND idempotency_key = :key
                  AND expires_at <= now()
                """)
                .param("principal", principalKey)
                .param("method", method)
                .param("path", path)
                .param("key", key)
                .update();

        int inserted = jdbc.sql("""
                INSERT INTO idempotency_keys (
                    principal_key, http_method, request_path, idempotency_key,
                    request_hash, state, expires_at
                )
                VALUES (:principal, :method, :path, :key, :hash, 'IN_PROGRESS', :expiresAt)
                ON CONFLICT DO NOTHING
                """)
                .param("principal", principalKey)
                .param("method", method)
                .param("path", path)
                .param("key", key)
                .param("hash", requestHash)
                .param("expiresAt", OffsetDateTime.now().plusHours(ttlHours))
                .update();

        if (inserted == 1) {
            return new ClaimResult.Proceed();
        }

        Optional<StoredRow> existing = jdbc.sql("""
                SELECT request_hash, state, response_status, response_content_type, response_body
                FROM idempotency_keys
                WHERE principal_key = :principal AND http_method = :method
                  AND request_path = :path AND idempotency_key = :key
                """)
                .param("principal", principalKey)
                .param("method", method)
                .param("path", path)
                .param("key", key)
                .query(StoredRow.class)
                .optional();

        if (existing.isEmpty()) {
            return new ClaimResult.InProgress();
        }

        StoredRow row = existing.get();
        if (!MessageDigest.isEqual(row.requestHash(), requestHash)) {
            return new ClaimResult.PayloadMismatch();
        }
        if ("COMPLETED".equals(row.state()) && row.responseStatus() != null) {
            return new ClaimResult.Replay(
                    row.responseStatus(),
                    row.responseContentType(),
                    row.responseBody() == null ? new byte[0] : row.responseBody());
        }
        return new ClaimResult.InProgress();
    }

    public void complete(String principalKey, String method, String path, String key,
            int status, String contentType, byte[] body) {
        jdbc.sql("""
                UPDATE idempotency_keys
                SET state = 'COMPLETED',
                    response_status = :status,
                    response_content_type = :contentType,
                    response_body = :body
                WHERE principal_key = :principal AND http_method = :method
                  AND request_path = :path AND idempotency_key = :key
                """)
                .param("status", status)
                .param("contentType", contentType)
                .param("body", body)
                .param("principal", principalKey)
                .param("method", method)
                .param("path", path)
                .param("key", key)
                .update();
    }

    public void release(String principalKey, String method, String path, String key) {
        jdbc.sql("""
                DELETE FROM idempotency_keys
                WHERE principal_key = :principal AND http_method = :method
                  AND request_path = :path AND idempotency_key = :key
                  AND state = 'IN_PROGRESS'
                """)
                .param("principal", principalKey)
                .param("method", method)
                .param("path", path)
                .param("key", key)
                .update();
    }
}

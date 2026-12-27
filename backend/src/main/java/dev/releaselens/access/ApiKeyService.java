package dev.releaselens.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ApiKeyService {
    public static final String KEY_PREFIX = "anv_";
    private static final Pattern API_KEY_PATTERN = Pattern.compile("^anv_[0-9a-f]{64}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;

    public ApiKeyService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record ApiKeySummary(
            UUID id,
            UUID userId,
            String name,
            String keyPrefix,
            Role role,
            OffsetDateTime createdAt,
            OffsetDateTime expiresAt,
            OffsetDateTime lastUsedAt,
            OffsetDateTime revokedAt) {
    }

    public record CreatedApiKey(ApiKeySummary key, String secret) {
    }

    private record ApiKeyAuthRow(UUID id, UUID userId, String ownerUsername, Role role, boolean userEnabled) {
    }

    public CreatedApiKey create(AuthenticatedPrincipal creator, String name, Role requestedRole, Integer expiresInDays) {
        if (!creator.role().canGrant(requestedRole)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Cannot create an API key with higher privileges than your own role");
        }
        byte[] randomBytes = new byte[32];
        RANDOM.nextBytes(randomBytes);
        String rawSecret = KEY_PREFIX + HexFormat.of().formatHex(randomBytes);
        String displayPrefix = rawSecret.substring(0, 12);
        byte[] digest = sha256(rawSecret);

        OffsetDateTime expiresAt = expiresInDays == null ? null : OffsetDateTime.now().plusDays(expiresInDays);
        ApiKeySummary summary = jdbc.sql("""
                INSERT INTO api_keys (user_id, name, key_prefix, key_digest, role, expires_at)
                VALUES (:userId, :name, :keyPrefix, :digest, :role, :expiresAt)
                RETURNING id, user_id, name, key_prefix, role, created_at, expires_at, last_used_at, revoked_at
                """)
                .param("userId", creator.userId())
                .param("name", name.strip())
                .param("keyPrefix", displayPrefix)
                .param("digest", digest)
                .param("role", requestedRole.name())
                .param("expiresAt", expiresAt)
                .query(ApiKeySummary.class)
                .single();

        return new CreatedApiKey(summary, rawSecret);
    }

    public Optional<AuthenticatedPrincipal> authenticate(String rawKey) {
        if (rawKey == null || !API_KEY_PATTERN.matcher(rawKey).matches()) {
            return Optional.empty();
        }
        byte[] digest = sha256(rawKey);
        Optional<ApiKeyAuthRow> row = jdbc.sql("""
                SELECT k.id,
                       k.user_id,
                       COALESCE(u.username, 'api-key:' || k.key_prefix) AS owner_username,
                       k.role,
                       COALESCE(u.enabled, true) AS user_enabled
                FROM api_keys k
                LEFT JOIN users u ON u.id = k.user_id
                WHERE k.key_digest = :digest
                  AND k.revoked_at IS NULL
                  AND (k.expires_at IS NULL OR k.expires_at > now())
                """)
                .param("digest", digest)
                .query(ApiKeyAuthRow.class)
                .optional();

        if (row.isEmpty() || !row.get().userEnabled()) {
            return Optional.empty();
        }

        ApiKeyAuthRow found = row.get();
        jdbc.sql("""
                UPDATE api_keys
                SET last_used_at = now()
                WHERE id = :id
                  AND (last_used_at IS NULL OR last_used_at < now() - interval '1 minute')
                """)
                .param("id", found.id())
                .update();

        return Optional.of(new AuthenticatedPrincipal(
                found.userId(),
                found.ownerUsername(),
                found.role(),
                "api_key"));
    }

    public List<ApiKeySummary> list(AuthenticatedPrincipal caller) {
        if (caller.role() == Role.ADMIN) {
            return jdbc.sql("""
                    SELECT id, user_id, name, key_prefix, role, created_at, expires_at, last_used_at, revoked_at
                    FROM api_keys
                    ORDER BY created_at DESC
                    """)
                    .query(ApiKeySummary.class)
                    .list();
        }
        if (caller.userId() == null) {
            return List.of();
        }
        return jdbc.sql("""
                SELECT id, user_id, name, key_prefix, role, created_at, expires_at, last_used_at, revoked_at
                FROM api_keys
                WHERE user_id = :userId
                ORDER BY created_at DESC
                """)
                .param("userId", caller.userId())
                .query(ApiKeySummary.class)
                .list();
    }

    public void revoke(AuthenticatedPrincipal caller, UUID keyId) {
        int updated;
        if (caller.role() == Role.ADMIN) {
            updated = jdbc.sql("""
                    UPDATE api_keys
                    SET revoked_at = now()
                    WHERE id = :id AND revoked_at IS NULL
                    """)
                    .param("id", keyId)
                    .update();
        } else {
            updated = jdbc.sql("""
                    UPDATE api_keys
                    SET revoked_at = now()
                    WHERE id = :id AND user_id = :userId AND revoked_at IS NULL
                    """)
                    .param("id", keyId)
                    .param("userId", caller.userId())
                    .update();
        }
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "API key not found or already revoked");
        }
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

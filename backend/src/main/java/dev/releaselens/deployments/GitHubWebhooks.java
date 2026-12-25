package dev.releaselens.deployments;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class GitHubWebhooks {
    private static final HexFormat HEX = HexFormat.of();
    private static final String ALGORITHM = "HmacSHA256";
    private static final String SIGNATURE_PREFIX = "sha256=";
    private final JdbcClient jdbc;
    private final byte[] signingKey;

    GitHubWebhooks(JdbcClient jdbc, @Value("${releaselens.github-webhook-key}") String signingKey) {
        if (!signingKey.isBlank() && !signingKey.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("RELEASELENS_GITHUB_WEBHOOK_KEY must be 64 lowercase hex characters");
        }
        this.jdbc = jdbc;
        this.signingKey = signingKey.isBlank() ? null : HEX.parseHex(signingKey);
    }

    record Setup(String path, String secret) {}

    record Binding(String serviceKey, long repositoryId, String repository, UUID secretNonce) {}

    Setup configure(UUID projectId, String serviceKey, long repositoryId) {
        requireEnabled();
        UUID nonce = UUID.randomUUID();
        int rows = jdbc.sql("""
                INSERT INTO github_webhooks (project_id, service_key, repository_id, secret_nonce)
                SELECT project_id, key, :repositoryId, :nonce FROM services
                WHERE project_id = :projectId AND key = :serviceKey
                ON CONFLICT (project_id) DO UPDATE
                SET service_key = excluded.service_key,
                    repository_id = excluded.repository_id,
                    secret_nonce = excluded.secret_nonce
                """)
                .param("projectId", projectId)
                .param("serviceKey", serviceKey)
                .param("repositoryId", repositoryId)
                .param("nonce", nonce)
                .update();
        if (rows == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Service is not registered for this project");
        }
        return new Setup("/api/v1/ingest/projects/" + projectId + "/github", secret(projectId, nonce));
    }

    Binding authenticate(UUID projectId, String signature, byte[] body) {
        requireEnabled();
        if (signature == null || !signature.startsWith(SIGNATURE_PREFIX)
                || signature.length() != SIGNATURE_PREFIX.length() + 64) {
            throw invalidSignature();
        }
        byte[] supplied;
        try {
            supplied = HEX.parseHex(signature.substring(SIGNATURE_PREFIX.length()));
        } catch (IllegalArgumentException exception) {
            throw invalidSignature();
        }
        Binding binding = jdbc.sql("""
                SELECT g.service_key, g.repository_id, p.repository, g.secret_nonce
                FROM github_webhooks g JOIN projects p ON p.id = g.project_id
                WHERE g.project_id = :projectId
                """)
                .param("projectId", projectId)
                .query(Binding.class)
                .optional()
                .orElseThrow(GitHubWebhooks::invalidSignature);
        byte[] secret = secret(projectId, binding.secretNonce()).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(supplied, hmac(secret, body))) {
            throw invalidSignature();
        }
        return binding;
    }

    private void requireEnabled() {
        if (signingKey == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GitHub webhooks are disabled");
        }
    }

    private String secret(UUID projectId, UUID nonce) {
        byte[] context = ("releaselens-github-webhook-v1:" + projectId + ":" + nonce)
                .getBytes(StandardCharsets.US_ASCII);
        return HEX.formatHex(hmac(signingKey, context));
    }

    private static byte[] hmac(byte[] key, byte[] content) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return mac.doFinal(content);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA-256 is unavailable", exception);
        }
    }

    private static ResponseStatusException invalidSignature() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid GitHub webhook signature");
    }
}

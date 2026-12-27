package dev.releaselens.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class SessionService {
    public static final String SESSION_COOKIE_NAME = "aanvaya_session";
    public static final String HOST_SESSION_COOKIE_NAME = "__Host-aanvaya_session";
    public static final String CSRF_COOKIE_NAME = "XSRF-TOKEN";
    public static final String CSRF_HEADER_NAME = "X-XSRF-TOKEN";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private final JdbcClient jdbc;
    private final long sessionTtlSeconds;
    private final String cookieSecureMode;

    public SessionService(
            JdbcClient jdbc,
            @Value("${releaselens.security.session-ttl-seconds:43200}") long sessionTtlSeconds,
            @Value("${releaselens.security.cookie-secure:auto}") String cookieSecureMode) {
        this.jdbc = jdbc;
        this.sessionTtlSeconds = sessionTtlSeconds;
        this.cookieSecureMode = cookieSecureMode;
    }

    public record SessionTokens(String sessionToken, String csrfToken, long ttlSeconds) {
    }

    private record SessionRow(UUID userId, String username, Role role, boolean enabled) {
    }

    public SessionTokens createSession(UUID userId, HttpServletRequest request) {
        String rawSession = generateOpaqueToken();
        String csrfToken = generateOpaqueToken();
        byte[] digest = sha256(rawSession);
        OffsetDateTime expiresAt = OffsetDateTime.now().plusSeconds(sessionTtlSeconds);

        String ip = extractClientIp(request);
        String userAgent = request.getHeader("User-Agent");
        if (userAgent != null && userAgent.length() > 255) {
            userAgent = userAgent.substring(0, 255);
        }

        jdbc.sql("""
                INSERT INTO user_sessions (session_digest, user_id, expires_at, ip_address, user_agent)
                VALUES (:digest, :userId, :expiresAt, :ip, :ua)
                """)
                .param("digest", digest)
                .param("userId", userId)
                .param("expiresAt", expiresAt)
                .param("ip", ip)
                .param("ua", userAgent)
                .update();

        return new SessionTokens(rawSession, csrfToken, sessionTtlSeconds);
    }

    public Optional<AuthenticatedPrincipal> authenticateSession(String rawSession) {
        if (rawSession == null || rawSession.isBlank() || rawSession.length() > 128) {
            return Optional.empty();
        }
        byte[] digest = sha256(rawSession);
        return jdbc.sql("""
                SELECT u.id AS user_id, u.username, u.role, u.enabled
                FROM user_sessions s
                JOIN users u ON u.id = s.user_id
                WHERE s.session_digest = :digest
                  AND s.revoked_at IS NULL
                  AND s.expires_at > now()
                """)
                .param("digest", digest)
                .query(SessionRow.class)
                .optional()
                .filter(SessionRow::enabled)
                .map(row -> new AuthenticatedPrincipal(row.userId(), row.username(), row.role(), "cookie"));
    }

    public void revokeSession(String rawSession) {
        if (rawSession == null || rawSession.isBlank()) {
            return;
        }
        jdbc.sql("""
                UPDATE user_sessions
                SET revoked_at = now()
                WHERE session_digest = :digest AND revoked_at IS NULL
                """)
                .param("digest", sha256(rawSession))
                .update();
    }

    public void revokeAllForUser(UUID userId) {
        jdbc.sql("""
                UPDATE user_sessions
                SET revoked_at = now()
                WHERE user_id = :userId AND revoked_at IS NULL
                """)
                .param("userId", userId)
                .update();
    }

    public ResponseCookie buildSessionCookie(String rawSession, HttpServletRequest request, long maxAgeSeconds) {
        boolean secure = isSecureRequest(request);
        String name = secure ? HOST_SESSION_COOKIE_NAME : SESSION_COOKIE_NAME;
        return ResponseCookie.from(name, rawSession)
                .httpOnly(true)
                .secure(secure)
                .path("/")
                .sameSite("Lax")
                .maxAge(Duration.ofSeconds(maxAgeSeconds))
                .build();
    }

    public ResponseCookie buildCsrfCookie(String csrfToken, HttpServletRequest request, long maxAgeSeconds) {
        boolean secure = isSecureRequest(request);
        return ResponseCookie.from(CSRF_COOKIE_NAME, csrfToken)
                .httpOnly(false)
                .secure(secure)
                .path("/")
                .sameSite("Lax")
                .maxAge(Duration.ofSeconds(maxAgeSeconds))
                .build();
    }

    public String extractSessionCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (HOST_SESSION_COOKIE_NAME.equals(cookie.getName()) || SESSION_COOKIE_NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    public boolean hasValidCsrfToken(HttpServletRequest request) {
        String headerToken = request.getHeader(CSRF_HEADER_NAME);
        if (headerToken == null || headerToken.isBlank()) {
            return false;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return false;
        }
        for (Cookie cookie : cookies) {
            if (CSRF_COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null) {
                return MessageDigest.isEqual(
                        headerToken.getBytes(StandardCharsets.UTF_8),
                        cookie.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        return false;
    }

    private boolean isSecureRequest(HttpServletRequest request) {
        if ("true".equalsIgnoreCase(cookieSecureMode)) {
            return true;
        }
        if ("false".equalsIgnoreCase(cookieSecureMode)) {
            return false;
        }
        if (request.isSecure()) {
            return true;
        }
        String proto = request.getHeader("X-Forwarded-Proto");
        return "https".equalsIgnoreCase(proto);
    }

    static String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            String first = (comma > 0 ? forwarded.substring(0, comma) : forwarded).strip();
            if (!first.isBlank() && first.length() <= 64) {
                return first;
            }
        }
        return request.getRemoteAddr();
    }

    private static String generateOpaqueToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64_URL.encodeToString(bytes);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

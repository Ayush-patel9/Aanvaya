package dev.releaselens.scalability;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Set;
import java.util.regex.Pattern;
import dev.releaselens.access.AuthenticatedPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

@Component
public class IdempotencyFilter extends OncePerRequestFilter {
    public static final String HEADER_NAME = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "X-Idempotency-Replayed";
    private static final Pattern KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH");

    private final IdempotencyService idempotency;
    private final boolean enabled;

    public IdempotencyFilter(
            IdempotencyService idempotency,
            @Value("${releaselens.scalability.idempotency.enabled:true}") boolean enabled) {
        this.idempotency = idempotency;
        this.enabled = enabled;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!enabled) return true;
        if (!MUTATING_METHODS.contains(request.getMethod())) return true;
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/v1/")) return true;
        if (path.equals("/api/v1/auth/login") || path.equals("/api/v1/auth/logout")) return true;
        return request.getHeader(HEADER_NAME) == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader(HEADER_NAME);
        if (key == null || !KEY_PATTERN.matcher(key).matches()) {
            writeProblem(response, HttpStatus.BAD_REQUEST, "Bad Request",
                    "Idempotency-Key must be 1 to 128 characters using letters, digits, '.', '_', ':', or '-'.");
            return;
        }

        CachedBodyRequest wrappedRequest = new CachedBodyRequest(request);
        String principalKey = resolvePrincipalKey(wrappedRequest);
        String method = wrappedRequest.getMethod();
        String path = wrappedRequest.getRequestURI();
        byte[] requestHash = sha256(wrappedRequest.body());

        IdempotencyService.ClaimResult claim = idempotency.claim(principalKey, method, path, key, requestHash);
        if (claim instanceof IdempotencyService.ClaimResult.PayloadMismatch) {
            writeProblem(response, HttpStatus.UNPROCESSABLE_CONTENT, "Unprocessable Content",
                    "Idempotency-Key was already used with a different request payload.");
            return;
        }
        if (claim instanceof IdempotencyService.ClaimResult.InProgress) {
            response.setHeader(HttpHeaders.RETRY_AFTER, "1");
            writeProblem(response, HttpStatus.CONFLICT, "Conflict",
                    "A request with this Idempotency-Key is currently in progress.");
            return;
        }
        if (claim instanceof IdempotencyService.ClaimResult.Replay replay) {
            response.setStatus(replay.status());
            response.setHeader(REPLAYED_HEADER, "true");
            if (replay.contentType() != null && !replay.contentType().isBlank()) {
                response.setContentType(replay.contentType());
            }
            if (replay.body().length > 0) {
                response.getOutputStream().write(replay.body());
            }
            return;
        }

        ContentCachingResponseWrapper wrappedResponse = new ContentCachingResponseWrapper(response);
        boolean completed = false;
        try {
            chain.doFilter(wrappedRequest, wrappedResponse);
            int status = wrappedResponse.getStatus();
            if (status >= 500) {
                idempotency.release(principalKey, method, path, key);
            } else {
                idempotency.complete(principalKey, method, path, key,
                        status, wrappedResponse.getContentType(), wrappedResponse.getContentAsByteArray());
            }
            completed = true;
            wrappedResponse.copyBodyToResponse();
        } finally {
            if (!completed) {
                idempotency.release(principalKey, method, path, key);
            }
        }
    }

    private static String resolvePrincipalKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AuthenticatedPrincipal p) {
            return "u:" + p.username();
        }
        return "ip:" + request.getRemoteAddr();
    }

    private static void writeProblem(HttpServletResponse response, HttpStatus status, String title, String detail)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
                "{\"type\":\"about:blank\",\"title\":\"" + title + "\",\"status\":" + status.value()
                        + ",\"detail\":\"" + detail + "\"}");
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request) throws IOException {
            super(request);
            this.body = request.getInputStream().readAllBytes();
        }

        byte[] body() {
            return body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream stream = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return stream.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                }

                @Override
                public int read() {
                    return stream.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}

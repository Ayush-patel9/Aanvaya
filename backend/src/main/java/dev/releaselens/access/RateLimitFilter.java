package dev.releaselens.access;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RateLimitFilter extends OncePerRequestFilter {
    private static final long WINDOW_MILLIS = 60_000L;
    private static final int MAX_LOCAL_BUCKETS = 10_000;
    private static final DefaultRedisScript<List> REDIS_WINDOW_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            local ttl = redis.call('PTTL', KEYS[1])
            return {current, ttl}
            """, List.class);

    private final StringRedisTemplate redis;
    private final boolean enabled;
    private final int authLimit;
    private final int ingestLimit;
    private final int writeLimit;
    private final int readLimit;
    private final Map<String, LocalWindow> localWindows = new ConcurrentHashMap<>();

    public RateLimitFilter(
            ObjectProvider<StringRedisTemplate> redisProvider,
            @Value("${releaselens.security.rate-limit.enabled:true}") boolean enabled,
            @Value("${releaselens.security.rate-limit.auth-per-minute:10}") int authLimit,
            @Value("${releaselens.security.rate-limit.ingest-per-minute:120}") int ingestLimit,
            @Value("${releaselens.security.rate-limit.write-per-minute:60}") int writeLimit,
            @Value("${releaselens.security.rate-limit.read-per-minute:180}") int readLimit) {
        this.redis = redisProvider.getIfAvailable();
        this.enabled = enabled;
        this.authLimit = authLimit;
        this.ingestLimit = ingestLimit;
        this.writeLimit = writeLimit;
        this.readLimit = readLimit;
    }

    private record Tier(String name, int limit, boolean perIpOnly) {
    }

    private static final class LocalWindow {
        volatile long windowStartMillis;
        final AtomicInteger count = new AtomicInteger(0);

        LocalWindow(long now) {
            this.windowStartMillis = now;
        }
    }

    private record QuotaResult(long count, long resetEpochSeconds, long retryAfterSeconds) {
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!enabled) {
            return true;
        }
        String path = request.getRequestURI();
        return path == null || !path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Tier tier = classify(request);
        String subject = resolveSubject(request, tier.perIpOnly());
        String key = "rl:" + tier.name() + ":" + subject;

        QuotaResult quota = increment(key);
        long remaining = Math.max(0L, tier.limit() - quota.count());
        response.setHeader("X-RateLimit-Limit", String.valueOf(tier.limit()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
        response.setHeader("X-RateLimit-Reset", String.valueOf(quota.resetEpochSeconds()));

        if (quota.count() > tier.limit()) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1L, quota.retryAfterSeconds())));
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("""
                    {"type":"about:blank","title":"Too Many Requests","status":429,"detail":"Rate limit exceeded. Please retry later."}""");
            return;
        }

        chain.doFilter(request, response);
    }

    private Tier classify(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path.equals("/api/v1/auth/login") || path.equals("/api/v1/auth/bootstrap")) {
            return new Tier("auth", authLimit, true);
        }
        if (path.startsWith("/api/v1/ingest/")) {
            return new Tier("ingest", ingestLimit, true);
        }
        String method = request.getMethod();
        if (HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method) || HttpMethod.OPTIONS.matches(method)) {
            return new Tier("read", readLimit, false);
        }
        return new Tier("write", writeLimit, false);
    }

    private static String resolveSubject(HttpServletRequest request, boolean perIpOnly) {
        if (!perIpOnly) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AuthenticatedPrincipal p) {
                return "u:" + p.username();
            }
        }
        return "ip:" + SessionService.extractClientIp(request);
    }

    private QuotaResult increment(String key) {
        if (redis != null) {
            try {
                @SuppressWarnings("unchecked")
                List<Object> result = redis.execute(REDIS_WINDOW_SCRIPT, List.of(key), String.valueOf(WINDOW_MILLIS));
                if (result != null && result.size() >= 2) {
                    long count = ((Number) result.get(0)).longValue();
                    long ttlMillis = Math.max(1000L, ((Number) result.get(1)).longValue());
                    long resetEpoch = Instant.now().plusMillis(ttlMillis).getEpochSecond();
                    long retryAfter = (ttlMillis + 999L) / 1000L;
                    return new QuotaResult(count, resetEpoch, retryAfter);
                }
            } catch (RuntimeException ignored) {
                // Fall back to bounded in-memory rate limiting if Redis is unavailable.
            }
        }
        return incrementLocal(key);
    }

    private QuotaResult incrementLocal(String key) {
        long now = System.currentTimeMillis();
        if (localWindows.size() > MAX_LOCAL_BUCKETS) {
            localWindows.entrySet().removeIf(entry -> now - entry.getValue().windowStartMillis >= WINDOW_MILLIS);
        }
        LocalWindow window = localWindows.computeIfAbsent(key, ignored -> new LocalWindow(now));
        long count;
        long elapsed;
        synchronized (window) {
            if (now - window.windowStartMillis >= WINDOW_MILLIS) {
                window.windowStartMillis = now;
                window.count.set(0);
            }
            count = window.count.incrementAndGet();
            elapsed = now - window.windowStartMillis;
        }
        long remainingMillis = Math.max(1000L, WINDOW_MILLIS - elapsed);
        long resetEpoch = (now + remainingMillis) / 1000L;
        long retryAfter = (remainingMillis + 999L) / 1000L;
        return new QuotaResult(count, resetEpoch, retryAfter);
    }
}

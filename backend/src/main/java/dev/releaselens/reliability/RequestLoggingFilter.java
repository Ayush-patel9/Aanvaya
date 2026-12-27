package dev.releaselens.reliability;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import dev.releaselens.access.AuthenticatedPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RequestLoggingFilter extends OncePerRequestFilter {
    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String RESPONSE_TIME_HEADER = "X-Response-Time-Ms";
    public static final String API_TIMEOUT_HEADER = "X-Api-Timeout-Ms";

    private static final Logger LOG = LoggerFactory.getLogger(RequestLoggingFilter.class);
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");

    private final LatencyMetrics latencyMetrics;
    private final String instanceId;
    private final long apiTimeoutMs;

    public RequestLoggingFilter(
            LatencyMetrics latencyMetrics,
            @Value("${releaselens.scalability.instance-id:api-local}") String instanceId,
            @Value("${releaselens.reliability.api-timeout-ms:10000}") long apiTimeoutMs) {
        this.latencyMetrics = latencyMetrics;
        this.instanceId = instanceId;
        this.apiTimeoutMs = apiTimeoutMs;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String incoming = request.getHeader(REQUEST_ID_HEADER);
        String requestId = (incoming != null && SAFE_REQUEST_ID.matcher(incoming).matches())
                ? incoming
                : UUID.randomUUID().toString();

        String method = request.getMethod();
        String path = request.getRequestURI();
        long startNanos = System.nanoTime();

        response.setHeader(REQUEST_ID_HEADER, requestId);
        if (path != null && path.startsWith("/api/v1/")) {
            response.setHeader(API_TIMEOUT_HEADER, String.valueOf(apiTimeoutMs));
        }

        MDC.put("requestId", requestId);
        MDC.put("instanceId", instanceId);
        MDC.put("httpMethod", method);
        MDC.put("httpPath", path);
        try {
            chain.doFilter(request, response);
        } finally {
            long durationNanos = System.nanoTime() - startNanos;
            long durationMs = durationNanos / 1_000_000L;
            int status = response.getStatus();
            response.setHeader(RESPONSE_TIME_HEADER, String.valueOf(durationMs));

            String principal = resolvePrincipal();
            MDC.put("principal", principal);
            MDC.put("httpStatus", String.valueOf(status));
            MDC.put("durationMs", String.valueOf(durationMs));

            if (path != null && path.startsWith("/api/v1/")) {
                latencyMetrics.record(durationNanos, status);
                if (status >= 500) {
                    LOG.error("http_request_completed method={} path={} status={} durationMs={} principal={}",
                            method, path, status, durationMs, principal);
                } else if (durationMs > apiTimeoutMs) {
                    LOG.warn("http_request_slow method={} path={} status={} durationMs={} timeoutMs={} principal={}",
                            method, path, status, durationMs, apiTimeoutMs, principal);
                } else {
                    LOG.info("http_request_completed method={} path={} status={} durationMs={} principal={}",
                            method, path, status, durationMs, principal);
                }
            }
            MDC.clear();
        }
    }

    private static String resolvePrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof AuthenticatedPrincipal p) {
            return p.username();
        }
        return "anonymous";
    }
}

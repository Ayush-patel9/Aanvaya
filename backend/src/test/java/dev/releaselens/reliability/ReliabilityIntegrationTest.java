package dev.releaselens.reliability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLTimeoutException;
import java.util.UUID;
import dev.releaselens.access.ApiErrors;
import dev.releaselens.resilience.CircuitBreakerRegistry;
import dev.releaselens.resilience.CircuitOpenException;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class ReliabilityIntegrationTest {

    @RestController
    static class ProbeController {
        @GetMapping("/api/v1/probe/ok")
        String ok() {
            return "{\"ok\":true}";
        }

        @GetMapping("/api/v1/probe/db-timeout")
        String dbTimeout() {
            throw new QueryTimeoutException("statement timeout");
        }

        @GetMapping("/api/v1/probe/sql-timeout")
        String sqlTimeout() throws SQLTimeoutException {
            throw new SQLTimeoutException("socket read timed out");
        }

        @GetMapping("/api/v1/probe/circuit-open")
        String circuitOpen() {
            throw new CircuitOpenException("ollama");
        }
    }

    @Test
    void latencyMetricsComputesRollingP50P95P99AndErrorRates() {
        LatencyMetrics metrics = new LatencyMetrics();
        for (int i = 1; i <= 100; i++) {
            int status = i > 95 ? 500 : (i == 95 ? 504 : 200);
            metrics.record(i * 1_000_000L, status);
        }

        LatencyMetrics.Snapshot snap = metrics.snapshot();
        assertEquals(100, snap.totalRequests());
        assertEquals(6, snap.totalErrors());
        assertEquals(1, snap.totalTimeouts());
        assertEquals(0.06, snap.errorRate(), 0.0001);
        assertEquals(50.0, snap.p50Ms(), 0.1);
        assertEquals(95.0, snap.p95Ms(), 0.1);
        assertEquals(99.0, snap.p99Ms(), 0.1);
        assertEquals(100.0, snap.maxMs(), 0.1);
    }

    @Test
    void requestLoggingFilterPropagatesValidRequestIdSanitizesInjectionAndClearsMdc() throws Exception {
        LatencyMetrics metrics = new LatencyMetrics();
        RequestLoggingFilter filter = new RequestLoggingFilter(metrics, "api-test-node", 10_000L);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new ApiErrors())
                .addFilters(filter)
                .build();

        // Valid X-Request-Id is echoed back with timeout and response-time headers.
        mvc.perform(get("/api/v1/probe/ok").header(RequestLoggingFilter.REQUEST_ID_HEADER, "trace-req-42"))
                .andExpect(status().isOk())
                .andExpect(header().string(RequestLoggingFilter.REQUEST_ID_HEADER, "trace-req-42"))
                .andExpect(header().string(RequestLoggingFilter.API_TIMEOUT_HEADER, "10000"))
                .andExpect(header().exists(RequestLoggingFilter.RESPONSE_TIME_HEADER));
        assertNull(MDC.get("requestId"));

        // CRLF/injection payload is replaced with a fresh UUID.
        String malicious = "bad\r\nFAKE_LOG_ENTRY";
        MvcResult result = mvc.perform(get("/api/v1/probe/ok")
                        .header(RequestLoggingFilter.REQUEST_ID_HEADER, malicious))
                .andExpect(status().isOk())
                .andReturn();
        String echoed = result.getResponse().getHeader(RequestLoggingFilter.REQUEST_ID_HEADER);
        assertNotEquals(malicious, echoed);
        assertTrue(echoed != null && !echoed.contains("\r") && !echoed.contains("\n"));
        assertEquals(2, metrics.snapshot().totalRequests());
        assertNull(MDC.get("requestId"));
    }

    @Test
    void apiErrorsMapsTimeoutsTo504AndCircuitOpenTo503() throws Exception {
        LatencyMetrics metrics = new LatencyMetrics();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new ApiErrors())
                .addFilters(new RequestLoggingFilter(metrics, "api-test-node", 10_000L))
                .build();

        mvc.perform(get("/api/v1/probe/db-timeout"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.status").value(504));

        mvc.perform(get("/api/v1/probe/sql-timeout"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.status").value(504));

        mvc.perform(get("/api/v1/probe/circuit-open"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503));

        assertEquals(3, metrics.snapshot().totalErrors());
        assertEquals(2, metrics.snapshot().totalTimeouts());
    }

    @Test
    void autoRollbackValidatesWebhookUrlAndBuildsClearBreachReasons() {
        String both = AutoRollbackService.buildBreachReason(true, true, 0.08, 0.05, 750.0, 500.0);
        assertTrue(both.contains("0.0800") && both.contains("750.0ms"));

        String latencyOnly = AutoRollbackService.buildBreachReason(false, true, 0.01, 0.05, 812.5, 500.0);
        assertTrue(latencyOnly.contains("812.5ms"));

        AutoRollbackService service = new AutoRollbackService(
                mock(JdbcClient.class), new ObjectMapper(), new CircuitBreakerRegistry(5, 15, 2), "secret");
        assertThrows(ResponseStatusException.class, () -> service.upsertPolicy(
                UUID.randomUUID(), "checkout", "production", true, 0.05, 500.0, 15,
                "ftp://evil.example/hook", "admin"));
        assertThrows(ResponseStatusException.class, () -> service.upsertPolicy(
                UUID.randomUUID(), "checkout", "production", true, 0.05, 500.0, 15,
                "https://user:pass@example.com/hook", "admin"));
    }
}

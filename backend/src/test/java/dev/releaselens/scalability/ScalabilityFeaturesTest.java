package dev.releaselens.scalability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import dev.releaselens.resilience.CircuitBreaker;
import dev.releaselens.resilience.CircuitOpenException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

class ScalabilityFeaturesTest {

    static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant initial) {
            this.instant = initial;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    @RestController
    static class CounterController {
        final AtomicInteger calls = new AtomicInteger();

        @PostMapping("/api/v1/projects")
        String create(@RequestBody String body) {
            int n = calls.incrementAndGet();
            return "{\"created\":" + n + "}";
        }
    }

    @Test
    void circuitBreakerTripsOpenFastFailsAndRecoversViaHalfOpen() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-27T12:00:00Z"));
        CircuitBreaker breaker = new CircuitBreaker("ollama", 2, Duration.ofSeconds(10), 2, clock);

        // Two failures trip circuit OPEN
        breaker.beforeCall();
        breaker.recordFailure();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.snapshot().state());

        breaker.beforeCall();
        breaker.recordFailure();
        assertEquals(CircuitBreaker.State.OPEN, breaker.snapshot().state());

        // Fast-fails immediately while OPEN
        assertThrows(CircuitOpenException.class, breaker::beforeCall);
        assertEquals(1, breaker.snapshot().totalRejected());

        // After openDuration elapses, transitions to HALF_OPEN for probe
        clock.advance(Duration.ofSeconds(10));
        breaker.beforeCall();
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.snapshot().state());

        // Second concurrent probe rejected while one probe is in flight
        assertThrows(CircuitOpenException.class, breaker::beforeCall);

        // First probe succeeds -> still HALF_OPEN (needs 2 successes)
        breaker.recordSuccess();
        assertEquals(CircuitBreaker.State.HALF_OPEN, breaker.snapshot().state());

        // Second probe succeeds -> CLOSED
        breaker.beforeCall();
        breaker.recordSuccess();
        assertEquals(CircuitBreaker.State.CLOSED, breaker.snapshot().state());
        assertEquals(0, breaker.snapshot().consecutiveFailures());
    }

    @Test
    void idempotencyFilterReplaysCompletedResponseAndRejectsMismatchedPayload() throws Exception {
        IdempotencyService service = mock(IdempotencyService.class);
        CounterController controller = new CounterController();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new IdempotencyFilter(service, true), new InstanceHeaderFilter("api-node-2"))
                .build();

        // 1. First request proceeds
        when(service.claim(any(), eq("POST"), eq("/api/v1/projects"), eq("req-123"), any()))
                .thenReturn(new IdempotencyService.ClaimResult.Proceed());

        mvc.perform(post("/api/v1/projects")
                        .header(IdempotencyFilter.HEADER_NAME, "req-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"demo\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string(InstanceHeaderFilter.HEADER_NAME, "api-node-2"))
                .andExpect(content().string("{\"created\":1}"));
        verify(service, times(1)).complete(any(), eq("POST"), eq("/api/v1/projects"), eq("req-123"),
                eq(200), any(), any());
        assertEquals(1, controller.calls.get());

        // 2. Retry with same key replays stored response without invoking controller again
        when(service.claim(any(), eq("POST"), eq("/api/v1/projects"), eq("req-123"), any()))
                .thenReturn(new IdempotencyService.ClaimResult.Replay(
                        200, MediaType.APPLICATION_JSON_VALUE, "{\"created\":1}".getBytes(StandardCharsets.UTF_8)));

        mvc.perform(post("/api/v1/projects")
                        .header(IdempotencyFilter.HEADER_NAME, "req-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"demo\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string(IdempotencyFilter.REPLAYED_HEADER, "true"))
                .andExpect(content().string("{\"created\":1}"));
        assertEquals(1, controller.calls.get());

        // 3. Reusing same key with different payload returns 422
        when(service.claim(any(), eq("POST"), eq("/api/v1/projects"), eq("req-123"), any()))
                .thenReturn(new IdempotencyService.ClaimResult.PayloadMismatch());

        mvc.perform(post("/api/v1/projects")
                        .header(IdempotencyFilter.HEADER_NAME, "req-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"different\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.status").value(422));

        // 4. Concurrent in-flight request returns 409 Conflict with Retry-After
        when(service.claim(any(), eq("POST"), eq("/api/v1/projects"), eq("req-999"), any()))
                .thenReturn(new IdempotencyService.ClaimResult.InProgress());

        mvc.perform(post("/api/v1/projects")
                        .header(IdempotencyFilter.HEADER_NAME, "req-999")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"demo\"}"))
                .andExpect(status().isConflict())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"));

        // 5. Invalid key format returns 400
        mvc.perform(post("/api/v1/projects")
                        .header(IdempotencyFilter.HEADER_NAME, "bad key with spaces!")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"demo\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        assertTrue(controller.calls.get() == 1);
    }
}

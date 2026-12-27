package dev.releaselens.resilience;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class CircuitBreakerRegistry {
    private final int failureThreshold;
    private final Duration openDuration;
    private final int halfOpenSuccessThreshold;
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    public CircuitBreakerRegistry(
            @Value("${releaselens.scalability.circuit-breaker.failure-threshold:5}") int failureThreshold,
            @Value("${releaselens.scalability.circuit-breaker.open-duration-seconds:15}") long openDurationSeconds,
            @Value("${releaselens.scalability.circuit-breaker.half-open-success-threshold:2}") int halfOpenSuccessThreshold) {
        this.failureThreshold = failureThreshold;
        this.openDuration = Duration.ofSeconds(openDurationSeconds);
        this.halfOpenSuccessThreshold = halfOpenSuccessThreshold;
    }

    public CircuitBreaker get(String name) {
        return breakers.computeIfAbsent(name, key ->
                new CircuitBreaker(key, failureThreshold, openDuration, halfOpenSuccessThreshold));
    }

    public List<CircuitBreaker.Snapshot> snapshots() {
        return breakers.values().stream()
                .map(CircuitBreaker::snapshot)
                .sorted(Comparator.comparing(CircuitBreaker.Snapshot::name))
                .toList();
    }
}

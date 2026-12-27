package dev.releaselens.resilience;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

public class CircuitBreaker {
    public enum State {
        CLOSED, OPEN, HALF_OPEN
    }

    public record Snapshot(
            String name,
            State state,
            int consecutiveFailures,
            int halfOpenSuccesses,
            long totalRejected,
            Instant lastOpenedAt) {
    }

    private final String name;
    private final int failureThreshold;
    private final Duration openDuration;
    private final int halfOpenSuccessThreshold;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private int halfOpenSuccesses;
    private long totalRejected;
    private Instant lastOpenedAt;
    private boolean halfOpenProbeInFlight;

    public CircuitBreaker(String name, int failureThreshold, Duration openDuration, int halfOpenSuccessThreshold) {
        this(name, failureThreshold, openDuration, halfOpenSuccessThreshold, Clock.systemUTC());
    }

    public CircuitBreaker(String name, int failureThreshold, Duration openDuration,
            int halfOpenSuccessThreshold, Clock clock) {
        if (failureThreshold < 1) throw new IllegalArgumentException("failureThreshold must be >= 1");
        if (halfOpenSuccessThreshold < 1) throw new IllegalArgumentException("halfOpenSuccessThreshold must be >= 1");
        this.name = name;
        this.failureThreshold = failureThreshold;
        this.openDuration = openDuration;
        this.halfOpenSuccessThreshold = halfOpenSuccessThreshold;
        this.clock = clock;
    }

    public <T> T execute(Supplier<T> call) {
        beforeCall();
        try {
            T result = call.get();
            recordSuccess();
            return result;
        } catch (RuntimeException failure) {
            recordFailure();
            throw failure;
        }
    }

    public synchronized void beforeCall() {
        if (state == State.OPEN) {
            Instant now = clock.instant();
            if (lastOpenedAt != null && !now.isBefore(lastOpenedAt.plus(openDuration))) {
                state = State.HALF_OPEN;
                halfOpenSuccesses = 0;
                halfOpenProbeInFlight = true;
                return;
            }
            totalRejected++;
            throw new CircuitOpenException(name);
        }
        if (state == State.HALF_OPEN) {
            if (halfOpenProbeInFlight) {
                totalRejected++;
                throw new CircuitOpenException(name);
            }
            halfOpenProbeInFlight = true;
        }
    }

    public synchronized void recordSuccess() {
        consecutiveFailures = 0;
        if (state == State.HALF_OPEN) {
            halfOpenProbeInFlight = false;
            halfOpenSuccesses++;
            if (halfOpenSuccesses >= halfOpenSuccessThreshold) {
                state = State.CLOSED;
                halfOpenSuccesses = 0;
            }
        }
    }

    public synchronized void recordFailure() {
        if (state == State.HALF_OPEN) {
            halfOpenProbeInFlight = false;
            tripOpen();
            return;
        }
        if (state == State.CLOSED) {
            consecutiveFailures++;
            if (consecutiveFailures >= failureThreshold) {
                tripOpen();
            }
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(name, state, consecutiveFailures, halfOpenSuccesses, totalRejected, lastOpenedAt);
    }

    private void tripOpen() {
        state = State.OPEN;
        lastOpenedAt = clock.instant();
        halfOpenSuccesses = 0;
        halfOpenProbeInFlight = false;
    }
}

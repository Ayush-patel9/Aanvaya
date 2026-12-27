package dev.releaselens.pipeline;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

final class CircuitBreaker {
    enum State {
        CLOSED, OPEN, HALF_OPEN
    }

    private final int failureThreshold;
    private final Duration openDuration;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private Instant lastOpenedAt;
    private boolean probeInFlight;

    CircuitBreaker(int failureThreshold, Duration openDuration) {
        this(failureThreshold, openDuration, Clock.systemUTC());
    }

    CircuitBreaker(int failureThreshold, Duration openDuration, Clock clock) {
        this.failureThreshold = failureThreshold;
        this.openDuration = openDuration;
        this.clock = clock;
    }

    synchronized boolean allowCall() {
        if (state == State.OPEN) {
            if (lastOpenedAt != null && !clock.instant().isBefore(lastOpenedAt.plus(openDuration))) {
                state = State.HALF_OPEN;
                probeInFlight = true;
                return true;
            }
            return false;
        }
        if (state == State.HALF_OPEN) {
            if (probeInFlight) {
                return false;
            }
            probeInFlight = true;
        }
        return true;
    }

    synchronized void recordSuccess() {
        consecutiveFailures = 0;
        probeInFlight = false;
        state = State.CLOSED;
    }

    synchronized void recordFailure() {
        probeInFlight = false;
        if (state == State.HALF_OPEN) {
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

    synchronized State state() {
        return state;
    }

    private void tripOpen() {
        state = State.OPEN;
        lastOpenedAt = clock.instant();
    }
}

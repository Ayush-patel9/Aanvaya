package dev.releaselens.reliability;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

@Component
public class LatencyMetrics {
    private static final int WINDOW_SIZE = 1024;

    private final long[] samplesMicros = new long[WINDOW_SIZE];
    private final AtomicInteger writeIndex = new AtomicInteger(0);
    private final AtomicLong totalRequests = new AtomicLong(0);
    private final AtomicLong totalErrors = new AtomicLong(0);
    private final AtomicLong totalTimeouts = new AtomicLong(0);

    public record Snapshot(
            long totalRequests,
            long totalErrors,
            long totalTimeouts,
            double errorRate,
            int sampleCount,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double maxMs) {
    }

    public void record(long durationNanos, int status) {
        long micros = Math.max(0L, durationNanos / 1_000L);
        int idx = Math.floorMod(writeIndex.getAndIncrement(), WINDOW_SIZE);
        samplesMicros[idx] = micros;
        totalRequests.incrementAndGet();
        if (status >= 500) {
            totalErrors.incrementAndGet();
        }
        if (status == 504 || status == 408) {
            totalTimeouts.incrementAndGet();
        }
    }

    public Snapshot snapshot() {
        long count = totalRequests.get();
        long errors = totalErrors.get();
        long timeouts = totalTimeouts.get();
        int sampleCount = (int) Math.min(count, WINDOW_SIZE);
        if (sampleCount == 0) {
            return new Snapshot(0, errors, timeouts, 0.0, 0, 0.0, 0.0, 0.0, 0.0);
        }

        long[] copy = new long[sampleCount];
        System.arraycopy(samplesMicros, 0, copy, 0, sampleCount);
        Arrays.sort(copy);

        double errorRate = count == 0 ? 0.0 : (double) errors / count;
        return new Snapshot(
                count,
                errors,
                timeouts,
                round(errorRate),
                sampleCount,
                percentileMs(copy, 0.50),
                percentileMs(copy, 0.95),
                percentileMs(copy, 0.99),
                round(copy[sampleCount - 1] / 1000.0));
    }

    private static double percentileMs(long[] sortedMicros, double quantile) {
        int rank = (int) Math.ceil(quantile * sortedMicros.length) - 1;
        int index = Math.max(0, Math.min(sortedMicros.length - 1, rank));
        return round(sortedMicros[index] / 1000.0);
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}

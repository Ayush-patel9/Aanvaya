package dev.releaselens.pipeline;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

final class RegressionEngine {
    // Upper 5% quantile of the standard normal distribution.
    private static final double CRITICAL_Z = 1.6448536269514722;
    private static final double MIN_EXPECTED_COUNT = 5;
    private final double minimumRequests;
    private final double errorRateIncrease;
    private final double latencyRelativeIncrease;
    private final double latencyAbsoluteIncrease;

    RegressionEngine(double minimumRequests, double errorRateIncrease, double latencyRelativeIncrease,
            double latencyAbsoluteIncrease) {
        requireAtLeast("Minimum requests", minimumRequests, 1);
        requireAtLeast("Error rate increase", errorRateIncrease, 0);
        requireAtLeast("Relative latency increase", latencyRelativeIncrease, 0);
        requireAtLeast("Absolute latency increase", latencyAbsoluteIncrease, 0);
        if (errorRateIncrease > 1) {
            throw new IllegalArgumentException("Error rate increase must be a fraction between 0 and 1");
        }
        this.minimumRequests = minimumRequests;
        this.errorRateIncrease = errorRateIncrease;
        this.latencyRelativeIncrease = latencyRelativeIncrease;
        this.latencyAbsoluteIncrease = latencyAbsoluteIncrease;
    }

    Map<String, Object> evaluate(JsonNode telemetry) {
        String sourceStatus = telemetry.path("status").asString("UNKNOWN");
        if (!"COLLECTED".equals(sourceStatus)) {
            return Map.of("status", "INCONCLUSIVE", "reason", "Matched telemetry is unavailable",
                    "telemetryStatus", sourceStatus);
        }
        JsonNode before = telemetry.path("before");
        JsonNode after = telemetry.path("after");
        double beforeRequests = measurement(before, "requestCount");
        double afterRequests = measurement(after, "requestCount");
        if (!Double.isFinite(beforeRequests) || !Double.isFinite(afterRequests)) {
            return inconclusive("Request counts are missing or invalid");
        }
        if (beforeRequests < minimumRequests || afterRequests < minimumRequests) {
            return Map.of("status", "INCONCLUSIVE", "reason", "Traffic is below the configured minimum",
                    "minimumRequests", minimumRequests, "beforeRequests", beforeRequests, "afterRequests", afterRequests);
        }

        double baselineRate = measurement(before, "serverErrorRate");
        double releaseRate = measurement(after, "serverErrorRate");
        Map<String, Object> errors = errorSignal(beforeRequests, afterRequests, baselineRate, releaseRate);
        Map<String, Object> latency = latencySignal(before, after);
        String errorStatus = (String) errors.get("status");
        String latencyStatus = (String) latency.get("status");

        Map<String, Object> report = new LinkedHashMap<>();
        String result = decision("REGRESSION_DETECTED".equals(errorStatus)
                || "REGRESSION_DETECTED".equals(latencyStatus));
        if ("INCONCLUSIVE".equals(errorStatus) && "INCONCLUSIVE".equals(latencyStatus)) {
            result = "INCONCLUSIVE";
            report.put("reason", "Neither signal had enough evidence for a decision");
        }
        report.put("status", result);
        report.put("metric", "serverErrorRate");
        if (baselineRate <= 1 && releaseRate <= 1) {
            report.put("baselineRate", baselineRate);
            report.put("releaseRate", releaseRate);
            report.put("absoluteIncrease", difference(releaseRate, baselineRate));
        }
        report.put("threshold", errorRateIncrease);
        report.put("minimumRequests", minimumRequests);
        report.put("beforeRequests", beforeRequests);
        report.put("afterRequests", afterRequests);
        report.put("signals", Map.of("serverErrorRate", errors, "p95Latency", latency));
        return report;
    }

    private Map<String, Object> errorSignal(double beforeRequests, double afterRequests,
            double baselineRate, double releaseRate) {
        if (!(baselineRate <= 1 && releaseRate <= 1)) {
            return inconclusive("Server error rates are missing or invalid");
        }
        Map<String, Object> signal = new LinkedHashMap<>();
        signal.put("method", "ONE_SIDED_TWO_PROPORTION_Z_TEST");
        signal.put("alpha", 0.05);
        signal.put("criticalZ", CRITICAL_Z);
        double delta = difference(releaseRate, baselineRate);
        signal.put("absoluteIncrease", delta);
        signal.put("minimumIncrease", errorRateIncrease);
        double pooled = (beforeRequests * baselineRate + afterRequests * releaseRate)
                / (beforeRequests + afterRequests);
        double smallestExpectedCount = Math.min(beforeRequests, afterRequests) * Math.min(pooled, 1 - pooled);
        boolean material = crosses(delta, errorRateIncrease);
        if (smallestExpectedCount < MIN_EXPECTED_COUNT || !Double.isFinite(smallestExpectedCount)) {
            signal.put("status", material ? "INCONCLUSIVE" : decision(false));
            signal.put("reason", material ? "Expected counts are too small for the normal approximation"
                    : "Observed error increase is below the configured minimum");
            return signal;
        }
        double standardError = Math.sqrt(pooled * (1 - pooled) * (1 / beforeRequests + 1 / afterRequests));
        double z = delta / standardError;
        signal.put("zScore", z);
        signal.put("status", decision(material && z >= CRITICAL_Z));
        if (!material) {
            signal.put("reason", "Observed error increase is below the configured minimum");
        } else if (z < CRITICAL_Z) {
            signal.put("reason", "Observed error increase did not reach statistical significance");
        }
        return signal;
    }

    private Map<String, Object> latencySignal(JsonNode before, JsonNode after) {
        double baseline = measurement(before, "p95LatencySeconds");
        double release = measurement(after, "p95LatencySeconds");
        if (!Double.isFinite(baseline) || !Double.isFinite(release)) {
            return inconclusive("Matched p95 latency histograms are unavailable");
        }
        double delta = difference(release, baseline);
        double threshold = Math.max(latencyAbsoluteIncrease, baseline * latencyRelativeIncrease);
        return Map.of("status", decision(crosses(delta, threshold)), "method", "P95_THRESHOLD", "baselineSeconds", baseline,
                "releaseSeconds", release, "absoluteIncreaseSeconds", delta,
                "minimumIncreaseSeconds", latencyAbsoluteIncrease, "minimumRelativeIncrease", latencyRelativeIncrease);
    }

    private static Map<String, Object> inconclusive(String reason) {
        return Map.of("status", "INCONCLUSIVE", "reason", reason);
    }

    private static double measurement(JsonNode window, String field) {
        JsonNode value = window.path(field);
        double number = value.isNumber() ? value.asDouble() : Double.NaN;
        return Double.isFinite(number) && number >= 0 ? number : Double.NaN;
    }

    private static double difference(double release, double baseline) {
        return BigDecimal.valueOf(release).subtract(BigDecimal.valueOf(baseline)).doubleValue();
    }

    private static boolean crosses(double increase, double threshold) {
        return increase > 0 && increase >= threshold;
    }

    private static String decision(boolean regression) {
        return regression ? "REGRESSION_DETECTED" : "NO_REGRESSION_DETECTED";
    }

    private static void requireAtLeast(String name, double value, double minimum) {
        if (!Double.isFinite(value) || value < minimum) {
            throw new IllegalArgumentException(name + " must be finite and at least " + minimum);
        }
    }
}

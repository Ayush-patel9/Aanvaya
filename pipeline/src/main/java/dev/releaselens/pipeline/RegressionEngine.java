package dev.releaselens.pipeline;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

final class RegressionEngine {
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
        if (!(baselineRate <= 1 && releaseRate <= 1)) {
            return inconclusive("Server error rates are missing or invalid");
        }

        double errorDelta = difference(releaseRate, baselineRate);
        boolean errorRegression = crosses(errorDelta, errorRateIncrease);
        Map<String, Object> latency = latencySignal(before, after);
        boolean latencyRegression = "REGRESSION_DETECTED".equals(latency.get("status"));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("status", decision(errorRegression || latencyRegression));
        report.put("metric", "serverErrorRate");
        report.put("baselineRate", baselineRate);
        report.put("releaseRate", releaseRate);
        report.put("absoluteIncrease", errorDelta);
        report.put("threshold", errorRateIncrease);
        report.put("minimumRequests", minimumRequests);
        report.put("beforeRequests", beforeRequests);
        report.put("afterRequests", afterRequests);
        report.put("signals", Map.of("serverErrorRate", Map.of("status", decision(errorRegression)), "p95Latency", latency));
        return report;
    }

    private Map<String, Object> latencySignal(JsonNode before, JsonNode after) {
        double baseline = measurement(before, "p95LatencySeconds");
        double release = measurement(after, "p95LatencySeconds");
        if (!Double.isFinite(baseline) || !Double.isFinite(release)) {
            return inconclusive("Matched p95 latency histograms are unavailable");
        }
        double delta = difference(release, baseline);
        double threshold = Math.max(latencyAbsoluteIncrease, baseline * latencyRelativeIncrease);
        return Map.of("status", decision(crosses(delta, threshold)), "baselineSeconds", baseline,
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

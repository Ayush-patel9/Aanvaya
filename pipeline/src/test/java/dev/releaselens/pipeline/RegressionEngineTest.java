package dev.releaselens.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class RegressionEngineTest {
    private final RegressionEngine engine = new RegressionEngine(100, 0.02, 0.25, 0.05);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void flagsMaterialAndSignificantIncrease() {
        JsonNode report = evaluate(1000, 0.02, 0.10, "null");
        assertEquals("REGRESSION_DETECTED", report.path("status").asString());
        assertEquals(7.53, report.at("/signals/serverErrorRate/zScore").asDouble(), 0.01);
    }

    @Test
    void materialIncreaseCanStillBeStatisticalNoise() {
        JsonNode report = evaluate(100, 0.10, 0.13, "null");
        assertEquals("NO_REGRESSION_DETECTED", report.path("status").asString());
        assertEquals("Observed error increase did not reach statistical significance",
                report.at("/signals/serverErrorRate/reason").asString());
    }

    @Test
    void significantButSubthresholdIncreaseDoesNotFlag() {
        JsonNode report = evaluate(100_000, 0.02, 0.03, "null");
        assertEquals("NO_REGRESSION_DETECTED", report.path("status").asString());
    }

    @Test
    void sparseErrorCountsLeaveMaterialIncreaseInconclusive() {
        JsonNode report = evaluate(100, 0.00, 0.02, "null");
        assertEquals("INCONCLUSIVE", report.path("status").asString());
    }

    @Test
    void latencyCanFlagIndependentlyOfErrorSignal() {
        JsonNode report = evaluate(100, 0.00, 0.02, "0.30");
        assertEquals("REGRESSION_DETECTED", report.path("status").asString());
        assertEquals("INCONCLUSIVE", report.at("/signals/serverErrorRate/status").asString());
        assertEquals("REGRESSION_DETECTED", report.at("/signals/p95Latency/status").asString());
    }

    private JsonNode evaluate(int requests, double baselineRate, double releaseRate, String releaseLatency) {
        JsonNode telemetry = json.readTree("""
                {"status":"COLLECTED","before":{"requestCount":%d,"serverErrorRate":%s,"p95LatencySeconds":0.20},
                "after":{"requestCount":%d,"serverErrorRate":%s,"p95LatencySeconds":%s}}
                """.formatted(requests, baselineRate, requests, releaseRate, releaseLatency));
        return json.valueToTree(engine.evaluate(telemetry));
    }
}

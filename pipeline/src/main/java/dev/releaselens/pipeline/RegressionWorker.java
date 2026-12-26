package dev.releaselens.pipeline;

import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Deterministic rollout gate over collected, matched before/after Prometheus windows. */
@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "regression")
class RegressionWorker {
    private final EvidenceJobs jobs;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final double minimumRequests;
    private final double errorRateIncrease;

    RegressionWorker(EvidenceJobs jobs, JdbcClient jdbc, ObjectMapper json,
            @Value("${releaselens.pipeline.minimum-requests}") double minimumRequests,
            @Value("${releaselens.pipeline.error-rate-increase}") double errorRateIncrease) {
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.json = json;
        this.minimumRequests = minimumRequests;
        this.errorRateIncrease = errorRateIncrease;
        if (!Double.isFinite(minimumRequests) || minimumRequests < 1
                || !Double.isFinite(errorRateIncrease) || errorRateIncrease < 0 || errorRateIncrease > 1) {
            throw new IllegalArgumentException("Regression minimum requests must be positive and error rate increase must be 0–1");
        }
    }

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void process() { jobs.process("regression", this::classify); }

    private Map<String, Object> classify(EvidenceJobs.Job job) {
        String raw = jdbc.sql("SELECT result::text FROM pipeline_evidence WHERE deployment_id=:id AND kind='telemetry'")
                .param("id", job.deploymentId()).query(String.class).optional().orElse(null);
        if (raw == null) throw new EvidenceHttp.Unavailable("Telemetry evidence is still pending");
        var telemetry = json.readTree(raw);
        if (!"COLLECTED".equals(telemetry.path("status").asString("")))
            return Map.of("status", "INCONCLUSIVE", "reason", "Matched baseline and release traffic was not available");
        var before = telemetry.path("before");
        var after = telemetry.path("after");
        double beforeRequests = before.path("requestCount").asDouble(0);
        double afterRequests = after.path("requestCount").asDouble(0);
        if (beforeRequests < minimumRequests || afterRequests < minimumRequests)
            return Map.of("status", "INCONCLUSIVE", "reason", "Traffic is below the configured minimum",
                    "minimumRequests", minimumRequests, "beforeRequests", beforeRequests, "afterRequests", afterRequests);
        double baselineRate = before.path("serverErrorRate").asDouble(0);
        double releaseRate = after.path("serverErrorRate").asDouble(0);
        double increase = releaseRate - baselineRate;
        boolean regressed = increase >= errorRateIncrease;
        return Map.of("status", regressed ? "REGRESSION_DETECTED" : "NO_REGRESSION_DETECTED",
                "metric", "serverErrorRate", "baselineRate", baselineRate, "releaseRate", releaseRate,
                "absoluteIncrease", increase, "threshold", errorRateIncrease,
                "minimumRequests", minimumRequests, "beforeRequests", beforeRequests, "afterRequests", afterRequests);
    }
}

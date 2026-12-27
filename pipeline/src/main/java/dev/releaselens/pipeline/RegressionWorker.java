package dev.releaselens.pipeline;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "regression")
class RegressionWorker {
    private final EvidenceJobs jobs;
    private final ObjectMapper json;
    private final RegressionEngine engine;
    private final Map<String, Double> defaults;

    RegressionWorker(EvidenceJobs jobs, ObjectMapper json,
            @Value("${releaselens.pipeline.minimum-requests}") double minimumRequests,
            @Value("${releaselens.pipeline.error-rate-increase}") double errorRateIncrease,
            @Value("${releaselens.pipeline.latency-relative-increase}") double latencyRelativeIncrease,
            @Value("${releaselens.pipeline.latency-absolute-increase-seconds}") double latencyAbsoluteIncrease) {
        this.jobs = jobs;
        this.json = json;
        this.engine = new RegressionEngine(minimumRequests, errorRateIncrease, latencyRelativeIncrease,
                latencyAbsoluteIncrease);
        this.defaults = Map.of("minimumRequests", minimumRequests, "errorRateIncrease", errorRateIncrease,
                "latencyRelativeIncrease", latencyRelativeIncrease,
                "latencyAbsoluteIncreaseSeconds", latencyAbsoluteIncrease);
    }

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void process() {
        jobs.process("regression", job -> {
            var telemetry = json.readTree(job.telemetryResult());
            var rules = job.regressionRules() == null ? null : json.readTree(job.regressionRules());
            var evaluator = rules == null ? engine : new RegressionEngine(rules.path("minimumRequests").asDouble(),
                    rules.path("errorRateIncrease").asDouble(), rules.path("latencyRelativeIncrease").asDouble(),
                    rules.path("latencyAbsoluteIncreaseSeconds").asDouble());
            var result = new LinkedHashMap<>(evaluator.evaluate(telemetry));
            result.put("rules", rules == null ? defaults : rules);
            result.put("rulesSource", rules == null ? "WORKER_DEFAULTS" : "PROJECT");
            return result;
        });
    }
}

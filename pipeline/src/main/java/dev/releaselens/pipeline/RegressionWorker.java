package dev.releaselens.pipeline;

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

    RegressionWorker(EvidenceJobs jobs, ObjectMapper json,
            @Value("${releaselens.pipeline.minimum-requests}") double minimumRequests,
            @Value("${releaselens.pipeline.error-rate-increase}") double errorRateIncrease,
            @Value("${releaselens.pipeline.latency-relative-increase}") double latencyRelativeIncrease,
            @Value("${releaselens.pipeline.latency-absolute-increase-seconds}") double latencyAbsoluteIncrease) {
        this.jobs = jobs;
        this.json = json;
        this.engine = new RegressionEngine(minimumRequests, errorRateIncrease, latencyRelativeIncrease,
                latencyAbsoluteIncrease);
    }

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void process() {
        jobs.process("regression", job -> engine.evaluate(json.readTree(job.telemetryResult())));
    }
}

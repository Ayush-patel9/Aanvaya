package dev.releaselens.pipeline;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "telemetry")
class TelemetryWorker {
    private final EvidenceJobs jobs;
    private final EvidenceHttp http;
    private final String prometheus;
    private final String counter;
    private final String latencyBucket;

    TelemetryWorker(EvidenceJobs jobs, EvidenceHttp http,
            @Value("${releaselens.pipeline.prometheus-url}") String prometheus,
            @Value("${releaselens.pipeline.request-counter}") String counter,
            @Value("${releaselens.pipeline.latency-bucket}") String latencyBucket) {
        if (!counter.matches("[a-zA-Z_:][a-zA-Z0-9_:]*")) {
            throw new IllegalArgumentException("Request counter must be a Prometheus metric name");
        }
        if (!latencyBucket.matches("[a-zA-Z_:][a-zA-Z0-9_:]*")) {
            throw new IllegalArgumentException("Latency bucket must be a Prometheus metric name");
        }
        this.latencyBucket = latencyBucket;
        this.jobs = jobs;
        this.http = http;
        this.prometheus = prometheus.replaceFirst("/+$", "");
        this.counter = counter;
    }

    record Window(String version, OffsetDateTime startsAt, OffsetDateTime endsAt, Double requestCount, Double serverErrorCount,
            Double serverErrorRate, Double p95LatencySeconds) {
        boolean hasTraffic() {
            return requestCount != null && requestCount > 0;
        }
    }

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void process() {
        jobs.process("telemetry", this::collect);
    }

    private Map<String, Object> collect(EvidenceJobs.Job job) {
        if (job.baselineVersion() == null) {
            return Map.of("status", "NO_BASELINE");
        }
        if (job.version().equals(job.baselineVersion()) && !job.commitSha().equals(job.baselineCommitSha())) {
            return Map.of("status", "AMBIGUOUS_VERSION",
                    "reason", "The baseline and release use the same telemetry version for different commits");
        }
        Window before = query(job, job.baselineVersion(), job.deployedAt());
        Window after = query(job, job.version(), job.deployedAt().plusSeconds(job.windowSeconds()));
        boolean matched = before.hasTraffic() && after.hasTraffic();
        String missing = !before.hasTraffic() && !after.hasTraffic() ? "baseline and release"
                : !before.hasTraffic() ? "baseline" : "release";
        String reason = "No matched HTTP counter increase in the " + missing + " observation window";
        if (!matched && !job.lastAttempt()) {
            throw new EvidenceHttp.Unavailable(reason);
        }
        return matched
                ? Map.of("status", "COLLECTED", "windowSeconds", job.windowSeconds(), "metric", counter,
                        "before", before, "after", after)
                : Map.of("status", "INSUFFICIENT_DATA", "windowSeconds", job.windowSeconds(), "metric", counter,
                        "before", before, "after", after, "reason", reason);
    }

    private Window query(EvidenceJobs.Job job, String version, OffsetDateTime end) {
        String selector = """
                {releaselens_project_id=%s, service_name=%s, deployment_environment_name=%s,
                 service_version=%s, http_response_status_code=~"[1-5][0-9][0-9]"}[%ds]
                """.formatted(label(job.projectId().toString()), label(job.serviceKey()),
                label(job.environmentKey()), label(version), job.windowSeconds()).strip();
        var results = query("sum by (http_response_status_code) (increase(" + counter + selector + "))", end);
        if (results.isEmpty()) {
            return new Window(version, end.minusSeconds(job.windowSeconds()), end, null, null, null, null);
        }
        double requests = 0;
        double errors = 0;
        for (var sample : results) {
            double estimate = sample.path("value").path(1).asDouble(Double.NaN);
            if (!Double.isFinite(estimate) || estimate < 0) {
                throw new EvidenceHttp.Unavailable("Prometheus returned an invalid counter estimate");
            }
            requests += estimate;
            if (sample.path("metric").path("http_response_status_code").asString("").startsWith("5")) {
                errors += estimate;
            }
        }
        Double p95 = requests > 0 ? latency(selector, end) : null;
        return new Window(version, end.minusSeconds(job.windowSeconds()), end, requests, errors, requests > 0 ? errors / requests : null, p95);
    }

    private Double latency(String selector, OffsetDateTime end) {
        var values = query("histogram_quantile(0.95, sum by (le) (increase("
                + latencyBucket + selector + ")))", end);
        double seconds = values.path(0).path("value").path(1).asDouble(Double.NaN);
        return Double.isFinite(seconds) && seconds >= 0 ? seconds : null;
    }

    private JsonNode query(String expression, OffsetDateTime end) {
        URI uri = URI.create(prometheus + "/api/v1/query?query=" + encode(expression) + "&time=" + encode(end.toString()));
        var response = http.get(uri, "");
        var results = response.path("data").path("result");
        if (!"success".equals(response.path("status").asString("")) || !results.isArray()) {
            throw new EvidenceHttp.Unavailable("Prometheus returned an invalid query result");
        }
        return results;
    }

    private static String label(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}

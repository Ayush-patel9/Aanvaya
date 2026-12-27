package dev.releaselens.pipeline;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "rca")
class RootCauseWorker {
    private static final int TRACE_LIMIT = 50;
    private static final int SPANS_PER_TRACE = 10;
    private final EvidenceJobs jobs;
    private final TempoTraces tempo;
    private final ObjectMapper json;
    private final int slowSpanMillis;
    private final XgboostRanker ranker;

    RootCauseWorker(EvidenceJobs jobs, TempoTraces tempo, ObjectMapper json, XgboostRanker ranker,
            @Value("${releaselens.pipeline.slow-span-millis}") int slowSpanMillis) {
        if (slowSpanMillis < 1) {
            throw new IllegalArgumentException("Slow span threshold must be positive");
        }
        this.jobs = jobs;
        this.json = json;
        this.ranker = ranker;
        this.tempo = tempo;
        this.slowSpanMillis = slowSpanMillis;
    }

    record Candidate(String operation, String signal, int baselineTraceCount, int releaseTraceCount,
            List<String> releaseTraceIds, Double modelScore) {}

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void process() {
        jobs.process("rca", this::analyze);
    }

    private Map<String, Object> analyze(EvidenceJobs.Job job) {
        var regression = json.readTree(job.regressionResult());
        String status = regression.path("status").asString("");
        if ("NO_REGRESSION_DETECTED".equals(status)) {
            return Map.of("status", "NOT_APPLICABLE", "reason", "No regression was detected");
        }
        if (!"REGRESSION_DETECTED".equals(status) || job.baselineVersion() == null) {
            return Map.of("status", "INCONCLUSIVE", "reason", "A detected regression and baseline are required");
        }

        Instant deployment = job.deployedAt().toInstant();
        var candidates = new ArrayList<Candidate>();
        var signals = regression.path("signals");
        // Reports from the earlier 5xx-only engine have no per-signal fields.
        if (signals.isMissingNode() || flagged(signals.path("serverErrorRate").path("status").asString(""))) {
            compare(job, deployment, "ERROR_SPAN", "span:status = error", candidates);
        }
        if (flagged(signals.path("p95Latency").path("status").asString(""))) {
            compare(job, deployment, "SLOW_SPAN", "span:duration >= " + slowSpanMillis + "ms", candidates);
        }
        var evidenceOrder = Comparator.comparingInt((Candidate c) -> c.releaseTraceCount() - c.baselineTraceCount())
                .reversed().thenComparing(Candidate::operation).thenComparing(Candidate::signal);
        candidates.sort(ranker.enabled()
                ? Comparator.comparingDouble((Candidate c) -> c.modelScore()).reversed().thenComparing(evidenceOrder)
                : evidenceOrder);
        return Map.of("status", candidates.isEmpty() ? "INSUFFICIENT_TRACE_EVIDENCE" : "HYPOTHESES_FOUND",
                "candidates", candidates.stream().limit(10).toList(),
                "rankingMethod", ranker.enabled() ? "XGBOOST" : "TRACE_COUNT_DELTA",
                "modelVersion", ranker.version(),
                "traceLimitPerWindowAndSignal", TRACE_LIMIT, "spanLimitPerTrace", SPANS_PER_TRACE,
                "slowSpanMillis", slowSpanMillis);
    }

    private void compare(EvidenceJobs.Job job, Instant deployment, String signal, String predicate,
            List<Candidate> candidates) {
        int seconds = job.windowSeconds();
        var before = search(job, job.baselineVersion(), deployment.minusSeconds(seconds), deployment, predicate);
        var after = search(job, job.version(), deployment, deployment.plusSeconds(seconds), predicate);
        after.forEach((operation, traceIds) -> {
            int baseline = before.getOrDefault(operation, Set.of()).size();
            if (traceIds.size() > baseline) {
                candidates.add(new Candidate(operation, signal, baseline, traceIds.size(),
                        traceIds.stream().limit(5).toList(), ranker.enabled()
                                ? ranker.score(baseline, traceIds.size(), "ERROR_SPAN".equals(signal)) : null));
            }
        });
    }

    private Map<String, Set<String>> search(EvidenceJobs.Job job, String version, Instant from, Instant to,
            String predicate) {
        var traces = tempo.search(job, version, from, to, TRACE_LIMIT, SPANS_PER_TRACE,
                " && " + predicate, " | select(span:name)");
        Map<String, Set<String>> operations = new HashMap<>();
        for (var trace : traces) {
            String traceId = trace.path("traceID").asString("");
            if (!TempoTraces.validTraceId(traceId)) {
                continue;
            }
            for (var span : trace.path("spanSet").path("spans")) {
                String name = span.path("name").asString("");
                if (TempoTraces.startsInWindow(span, from, to) && !name.isBlank()) {
                    operations.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(traceId);
                }
            }
        }
        return operations;
    }

    private static boolean flagged(String status) {
        return "REGRESSION_DETECTED".equals(status);
    }
}

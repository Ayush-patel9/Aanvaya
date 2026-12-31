package dev.releaselens.pipeline;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "rca")
class RootCauseWorker {
    private static final int TRACE_LIMIT = 50;
    private static final int SPANS_PER_TRACE = 10;
    private static final int SAMPLE_TRACE_LIMIT = 5;
    private final EvidenceJobs jobs;
    private final TempoTraces tempo;
    private final ObjectMapper json;
    private final int slowSpanMillis;
    private final XgboostRanker ranker;
    private final PythonAnalysis analysis;

    RootCauseWorker(EvidenceJobs jobs, TempoTraces tempo, ObjectMapper json, XgboostRanker ranker, PythonAnalysis analysis,
            @Value("${releaselens.pipeline.slow-span-millis}") int slowSpanMillis) {
        if (slowSpanMillis < 1) {
            throw new IllegalArgumentException("Slow span threshold must be positive");
        }
        this.jobs = jobs;
        this.json = json;
        this.ranker = ranker;
        this.analysis = analysis;
        this.tempo = tempo;
        this.slowSpanMillis = slowSpanMillis;
    }

    record Candidate(String operation, String signal, int baselineTraceCount, int releaseTraceCount,
            List<String> releaseTraceIds, Double modelScore) {}

    record WindowObservation(String status, String from, String to, int traceCount, int spanCount,
            int errorSpanCount, int slowSpanCount, List<String> sampleTraceIds, String sourceUrl) {}

    record SourceLink(String traceId, String url) {}

    static final class WindowAccumulator {
        final Instant from;
        final Instant to;
        final Set<String> traceIds = new LinkedHashSet<>();
        int spanCount;
        int errorSpanCount;
        int slowSpanCount;
        String sourceUrl;

        WindowAccumulator(Instant from, Instant to) {
            this.from = from;
            this.to = to;
        }

        void add(String traceId, String signal) {
            traceIds.add(traceId);
            spanCount++;
            if ("ERROR_SPAN".equals(signal)) {
                errorSpanCount++;
            } else if ("SLOW_SPAN".equals(signal)) {
                slowSpanCount++;
            }
        }

        void recordSourceUrl(String url) {
            if (this.sourceUrl == null && url != null && !url.isBlank()) {
                this.sourceUrl = url;
            }
        }

        WindowObservation build() {
            String status = traceIds.isEmpty() ? "NO_TRACES" : "COLLECTED";
            return new WindowObservation(
                    status,
                    from.toString(),
                    to.toString(),
                    traceIds.size(),
                    spanCount,
                    errorSpanCount,
                    slowSpanCount,
                    traceIds.stream().limit(SAMPLE_TRACE_LIMIT).toList(),
                    sourceUrl);
        }
    }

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
        int seconds = job.windowSeconds();
        var baselineAcc = new WindowAccumulator(deployment.minusSeconds(seconds), deployment);
        var releaseAcc = new WindowAccumulator(deployment, deployment.plusSeconds(seconds));

        var candidates = new ArrayList<Candidate>();
        var signals = regression.path("signals");
        // Reports from the earlier 5xx-only engine have no per-signal fields.
        if (signals.isMissingNode() || flagged(signals.path("serverErrorRate").path("status").asString(""))) {
            compare(job, "ERROR_SPAN", "span:status = error", baselineAcc, releaseAcc, candidates);
        }
        if (flagged(signals.path("p95Latency").path("status").asString(""))) {
            compare(job, "SLOW_SPAN", "span:duration >= " + slowSpanMillis + "ms", baselineAcc, releaseAcc, candidates);
        }
        var evidenceOrder = Comparator.comparingInt((Candidate c) -> c.releaseTraceCount() - c.baselineTraceCount())
                .reversed().thenComparing(Candidate::operation).thenComparing(Candidate::signal);
        if (analysis.enabled() && !candidates.isEmpty()) {
            var ordered = analysis.rank(candidates, ranker.enabled());
            candidates.clear();
            candidates.addAll(ordered);
        } else {
            candidates.sort(ranker.enabled()
                ? Comparator.comparingDouble((Candidate c) -> c.modelScore()).reversed().thenComparing(evidenceOrder)
                : evidenceOrder);
        }

        var baselineObs = baselineAcc.build();
        var releaseObs = releaseAcc.build();
        String traceEvidenceStatus = resolveTraceEvidenceStatus(baselineObs.traceCount(), releaseObs.traceCount());

        var linkedIds = new LinkedHashSet<String>();
        for (var candidate : candidates) {
            linkedIds.addAll(candidate.releaseTraceIds());
            if (linkedIds.size() >= 10) break;
        }
        if (linkedIds.isEmpty()) {
            linkedIds.addAll(releaseObs.sampleTraceIds());
            linkedIds.addAll(baselineObs.sampleTraceIds());
        }
        List<SourceLink> sourceLinks = linkedIds.stream()
                .limit(10)
                .map(id -> new SourceLink(id, tempo.traceUrl(id)))
                .toList();

        var traceEvidence = new LinkedHashMap<String, Object>();
        traceEvidence.put("status", traceEvidenceStatus);
        traceEvidence.put("baselineWindow", baselineObs);
        traceEvidence.put("releaseWindow", releaseObs);
        traceEvidence.put("sourceLinks", sourceLinks);

        var result = new LinkedHashMap<String, Object>();
        result.put("status", candidates.isEmpty() ? "INSUFFICIENT_TRACE_EVIDENCE" : "HYPOTHESES_FOUND");
        if (candidates.isEmpty() && !"COLLECTED".equals(traceEvidenceStatus)) {
            result.put("reason", reasonForMissingTraces(traceEvidenceStatus));
        }
        result.put("candidates", candidates.stream().limit(10).toList());
        result.put("traceEvidence", traceEvidence);
        result.put("rankingMethod", ranker.enabled() ? "XGBOOST" : "TRACE_COUNT_DELTA");
        result.put("modelVersion", ranker.version());
        if (analysis.enabled() && !candidates.isEmpty()) result.put("rankingEngine", "PYTHON");
        result.put("traceLimitPerWindowAndSignal", TRACE_LIMIT);
        result.put("spanLimitPerTrace", SPANS_PER_TRACE);
        result.put("slowSpanMillis", slowSpanMillis);
        return result;
    }

    static String resolveTraceEvidenceStatus(int baselineTraceCount, int releaseTraceCount) {
        if (baselineTraceCount == 0 && releaseTraceCount == 0) {
            return "NO_TRACES_IN_EITHER_WINDOW";
        }
        if (baselineTraceCount == 0) {
            return "NO_BASELINE_TRACES";
        }
        if (releaseTraceCount == 0) {
            return "NO_RELEASE_TRACES";
        }
        return "COLLECTED";
    }

    static String reasonForMissingTraces(String traceEvidenceStatus) {
        return switch (traceEvidenceStatus) {
            case "NO_BASELINE_TRACES" -> "No usable Tempo traces were found in the baseline window";
            case "NO_RELEASE_TRACES" -> "No usable Tempo traces were found in the release window";
            case "NO_TRACES_IN_EITHER_WINDOW" -> "No usable Tempo traces were found in either observation window";
            default -> "Insufficient trace evidence to rank candidate operations";
        };
    }

    private void compare(EvidenceJobs.Job job, String signal, String predicate,
            WindowAccumulator baselineAcc, WindowAccumulator releaseAcc, List<Candidate> candidates) {
        var before = search(job, job.baselineVersion(), baselineAcc, signal, predicate);
        var after = search(job, job.version(), releaseAcc, signal, predicate);
        after.forEach((operation, traceIds) -> {
            int baseline = before.getOrDefault(operation, Set.of()).size();
            if (traceIds.size() > baseline) {
                candidates.add(new Candidate(operation, signal, baseline, traceIds.size(),
                        traceIds.stream().limit(SAMPLE_TRACE_LIMIT).toList(), ranker.enabled()
                                ? ranker.score(baseline, traceIds.size(), "ERROR_SPAN".equals(signal)) : null));
            }
        });
    }

    private Map<String, Set<String>> search(EvidenceJobs.Job job, String version,
            WindowAccumulator accumulator, String signal, String predicate) {
        String filter = " && " + predicate;
        String projection = " | select(span:name)";
        accumulator.recordSourceUrl(tempo.searchUrl(
                job, version, accumulator.from, accumulator.to, TRACE_LIMIT, SPANS_PER_TRACE, filter, projection));
        var traces = tempo.search(
                job, version, accumulator.from, accumulator.to, TRACE_LIMIT, SPANS_PER_TRACE, filter, projection);
        return collectWindowOperations(traces, accumulator, signal);
    }

    static Map<String, Set<String>> collectWindowOperations(JsonNode traces,
            WindowAccumulator accumulator, String signal) {
        Map<String, Set<String>> operations = new HashMap<>();
        for (var trace : traces) {
            String traceId = trace.path("traceID").asString("");
            if (!TempoTraces.validTraceId(traceId)) {
                continue;
            }
            for (var span : trace.path("spanSet").path("spans")) {
                String name = span.path("name").asString("");
                if (TempoTraces.startsInWindow(span, accumulator.from, accumulator.to) && !name.isBlank()) {
                    operations.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(traceId);
                    accumulator.add(traceId, signal);
                }
            }
        }
        return operations;
    }

    private static boolean flagged(String status) {
        return "REGRESSION_DETECTED".equals(status);
    }
}

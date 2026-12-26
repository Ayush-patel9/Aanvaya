package dev.releaselens.pipeline;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "dependencies")
class DependencyWorker {
    private static final int TRACE_LIMIT = 20;
    private final EvidenceJobs jobs;
    private final TempoTraces tempo;

    DependencyWorker(EvidenceJobs jobs, TempoTraces tempo) {
        this.jobs = jobs;
        this.tempo = tempo;
    }

    record ServicePair(String source, String target) {}
    record Span(String service, String kind, String parentId) {}
    record Edge(String source, String target, int observedCalls, int traceCount, List<String> traceIds) {}

    private static class Observations {
        int calls;
        final Set<String> traceIds = new LinkedHashSet<>();
    }

    @Scheduled(fixedDelayString = "${releaselens.pipeline.poll-delay}")
    void process() {
        jobs.process("dependencies", this::collect);
    }

    private Map<String, Object> collect(EvidenceJobs.Job job) {
        Instant start = job.deployedAt().toInstant();
        Instant end = start.plusSeconds(job.windowSeconds());
        Map<ServicePair, Observations> observed = new HashMap<>();
        Set<String> sampled = new LinkedHashSet<>();
        for (var trace : tempo.search(job, job.version(), start, end, TRACE_LIMIT, 1, "", "")) {
            String traceId = trace.path("traceID").asString("");
            if (TempoTraces.validTraceId(traceId) && sampled.add(traceId)) {
                addDependencies(job, start, end, traceId, observed);
            }
        }

        List<Edge> edges = observed.entrySet().stream().map(entry -> {
            ServicePair pair = entry.getKey();
            Observations evidence = entry.getValue();
            return new Edge(pair.source(), pair.target(), evidence.calls, evidence.traceIds.size(),
                    evidence.traceIds.stream().limit(5).toList());
        }).sorted(Comparator.comparingInt(Edge::observedCalls).reversed()
                .thenComparing(Edge::source).thenComparing(Edge::target)).limit(100).toList();
        List<String> nodes = edges.stream().flatMap(edge -> Stream.of(edge.source(), edge.target()))
                .distinct().sorted().toList();
        String status = sampled.isEmpty() ? "NO_TRACES" : edges.isEmpty() ? "NO_DEPENDENCIES_OBSERVED" : "COLLECTED";
        return Map.of("status", status, "nodes", nodes, "edges", edges, "sampledTraceCount", sampled.size(),
                "traceLimit", TRACE_LIMIT, "windowStart", start, "windowEnd", end,
                "edgesTruncated", observed.size() > edges.size());
    }

    private void addDependencies(EvidenceJobs.Job job, Instant start, Instant end, String traceId,
            Map<ServicePair, Observations> observed) {
        Map<String, Span> spans = new HashMap<>();
        boolean matchesRelease = false;
        for (var batch : tempo.get(traceId)) {
            var resource = batch.path("resource").path("attributes");
            if (!job.projectId().toString().equals(attribute(resource, "releaselens.project.id"))
                    || !job.environmentKey().equals(attribute(resource, "deployment.environment.name"))) {
                continue;
            }
            String service = attribute(resource, "service.name");
            if (service.isBlank()) {
                continue;
            }
            boolean release = job.serviceKey().equals(service) && job.version().equals(attribute(resource, "service.version"));
            for (var scope : batch.path("scopeSpans")) {
                for (var span : scope.path("spans")) {
                    String id = span.path("spanId").asString("");
                    if (!id.isBlank() && TempoTraces.startsInWindow(span, start, end)) {
                        matchesRelease |= release;
                        spans.putIfAbsent(id, new Span(service, span.path("kind").asString(""),
                                span.path("parentSpanId").asString("")));
                    }
                }
            }
        }
        if (!matchesRelease) {
            return;
        }
        for (Span target : spans.values()) {
            Span source = spans.get(target.parentId());
            if (source == null || source.service().equals(target.service())
                    || !isClient(source.kind()) || !isServer(target.kind())) {
                continue;
            }
            var evidence = observed.computeIfAbsent(new ServicePair(source.service(), target.service()),
                    pair -> new Observations());
            evidence.calls++;
            evidence.traceIds.add(traceId);
        }
    }

    private static boolean isClient(String kind) {
        return "SPAN_KIND_CLIENT".equals(kind) || "3".equals(kind);
    }

    private static boolean isServer(String kind) {
        return "SPAN_KIND_SERVER".equals(kind) || "2".equals(kind);
    }

    private static String attribute(JsonNode attributes, String key) {
        for (var attribute : attributes) {
            if (key.equals(attribute.path("key").asString(""))) {
                return attribute.path("value").path("stringValue").asString("");
            }
        }
        return "";
    }
}

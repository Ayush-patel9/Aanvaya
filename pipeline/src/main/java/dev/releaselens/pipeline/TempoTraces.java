package dev.releaselens.pipeline;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class TempoTraces {
    private static final long TRACE_LOOKBACK_SECONDS = 600;
    private static final long TRACE_INGESTION_GRACE_SECONDS = 120;
    private final EvidenceHttp http;
    private final ObjectMapper json;
    private final String baseUrl;

    TempoTraces(EvidenceHttp http, ObjectMapper json, @Value("${releaselens.pipeline.tempo-url}") String baseUrl) {
        this.http = http;
        this.json = json;
        this.baseUrl = baseUrl.replaceFirst("/+$", "");
    }

    JsonNode search(EvidenceJobs.Job job, String version, Instant from, Instant to, int limit,
            int spansPerTrace, String additionalFilter, String projection) {
        String query = """
                { resource.releaselens.project.id = %s && resource.service.name = %s
                  && resource.deployment.environment.name = %s && resource.service.version = %s%s }%s
                """.formatted(json.writeValueAsString(job.projectId()), json.writeValueAsString(job.serviceKey()),
                json.writeValueAsString(job.environmentKey()), json.writeValueAsString(version),
                additionalFilter, projection).strip() + " with (most_recent=true)";
        // Tempo searches trace blocks. Include traces that started early or arrived late
        // and let consumers enforce the exact window on the returned spans.
        URI uri = URI.create(baseUrl + "/api/search?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&start=" + from.minusSeconds(TRACE_LOOKBACK_SECONDS).getEpochSecond() + "&end=" + (Math.min(to.plusSeconds(TRACE_INGESTION_GRACE_SECONDS).getEpochSecond(), Instant.now().getEpochSecond()) + 1)
                + "&limit=" + limit + "&spss=" + spansPerTrace);
        var result = http.get(uri, "");
        var traces = result.path("traces");
        if (!traces.isArray() && !result.path("metrics").isObject()) {
            throw new EvidenceHttp.Unavailable("Tempo returned an invalid search result");
        }
        return traces;
    }

    JsonNode get(String traceId) {
        if (!validTraceId(traceId)) {
            throw new IllegalArgumentException("Invalid Tempo trace ID");
        }
        var trace = http.get(URI.create(baseUrl + "/api/traces/" + traceId), "");
        var batches = trace.has("resourceSpans") ? trace.path("resourceSpans") : trace.path("batches");
        if (!batches.isArray()) {
            throw new EvidenceHttp.Unavailable("Tempo returned an invalid trace");
        }
        return batches;
    }

    static boolean validTraceId(String traceId) {
        return traceId.matches("[0-9a-fA-F]{1,32}");
    }

    static boolean startsInWindow(JsonNode span, Instant from, Instant to) {
        long nanos = span.path("startTimeUnixNano").asLong(-1);
        Instant start = Instant.ofEpochSecond(0, nanos);
        return nanos >= 0 && !start.isBefore(from) && start.isBefore(to);
    }
}

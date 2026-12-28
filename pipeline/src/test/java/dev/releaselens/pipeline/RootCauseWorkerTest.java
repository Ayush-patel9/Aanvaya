package dev.releaselens.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RootCauseWorkerTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void tempoSearchUrlIncludesProjectServiceEnvironmentAndVersion() {
        UUID projectId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        var job = new EvidenceJobs.Job(
                UUID.randomUUID(), projectId, "org/repo", "checkout", "production",
                "v2.1.0", "a".repeat(40), OffsetDateTime.ofInstant(Instant.parse("2026-12-28T06:00:00Z"), ZoneOffset.UTC),
                "v2.0.0", "b".repeat(40), 300, 0, "{}", "{}", "{}");
        var tempo = new TempoTraces(new EvidenceHttp(json), json, "http://tempo:3200/");

        Instant from = Instant.parse("2026-12-28T06:00:00Z");
        Instant to = Instant.parse("2026-12-28T06:05:00Z");
        String url = tempo.searchUrl(job, "v2.1.0", from, to, 50, 10, " && span:status = error", " | select(span:name)");
        String decoded = URLDecoder.decode(url, StandardCharsets.UTF_8);

        assertTrue(url.startsWith("http://tempo:3200/api/search?q="));
        assertTrue(decoded.contains("resource.releaselens.project.id = \"" + projectId + "\""));
        assertTrue(decoded.contains("resource.service.name = \"checkout\""));
        assertTrue(decoded.contains("resource.deployment.environment.name = \"production\""));
        assertTrue(decoded.contains("resource.service.version = \"v2.1.0\""));
        assertEquals("http://tempo:3200/api/traces/abcdef0123456789", tempo.traceUrl("abcdef0123456789"));
    }

    @Test
    void resolveTraceEvidenceStatusReportsMissingWindowsExplicitly() {
        assertEquals("NO_TRACES_IN_EITHER_WINDOW", RootCauseWorker.resolveTraceEvidenceStatus(0, 0));
        assertEquals("NO_BASELINE_TRACES", RootCauseWorker.resolveTraceEvidenceStatus(0, 3));
        assertEquals("NO_RELEASE_TRACES", RootCauseWorker.resolveTraceEvidenceStatus(4, 0));
        assertEquals("COLLECTED", RootCauseWorker.resolveTraceEvidenceStatus(4, 3));

        assertTrue(RootCauseWorker.reasonForMissingTraces("NO_BASELINE_TRACES").contains("baseline"));
        assertTrue(RootCauseWorker.reasonForMissingTraces("NO_RELEASE_TRACES").contains("release"));
        assertTrue(RootCauseWorker.reasonForMissingTraces("NO_TRACES_IN_EITHER_WINDOW").contains("either"));
        assertFalse(RootCauseWorker.reasonForMissingTraces("COLLECTED").isBlank());
    }

    @Test
    void collectWindowOperationsCountsSpansInsideWindowAndBuildsObservation() {
        Instant from = Instant.parse("2026-12-28T06:00:00Z");
        Instant to = Instant.parse("2026-12-28T06:05:00Z");
        long insideNanos = from.plusSeconds(30).toEpochMilli() * 1_000_000L;
        long outsideNanos = from.minusSeconds(30).toEpochMilli() * 1_000_000L;
        String payload = """
                [
                  {
                    "traceID": "0123456789abcdef0123456789abcdef",
                    "spanSet": {
                      "spans": [
                        {"name": "POST /checkout", "startTimeUnixNano": %d},
                        {"name": "POST /checkout", "startTimeUnixNano": %d}
                      ]
                    }
                  },
                  {
                    "traceID": "not-a-valid-hex-id",
                    "spanSet": {
                      "spans": [
                        {"name": "GET /ignored", "startTimeUnixNano": %d}
                      ]
                    }
                  }
                ]
                """.formatted(insideNanos, outsideNanos, insideNanos);

        var accumulator = new RootCauseWorker.WindowAccumulator(from, to);
        accumulator.recordSourceUrl("http://tempo:3200/api/search?q=test");
        var ops = RootCauseWorker.collectWindowOperations(json.readTree(payload), accumulator, "ERROR_SPAN");
        var obs = accumulator.build();

        assertEquals(1, ops.size());
        assertEquals("COLLECTED", obs.status());
        assertEquals(1, obs.traceCount());
        assertEquals(1, obs.spanCount());
        assertEquals(1, obs.errorSpanCount());
        assertEquals(0, obs.slowSpanCount());
        assertEquals("http://tempo:3200/api/search?q=test", obs.sourceUrl());
        assertEquals("0123456789abcdef0123456789abcdef", obs.sampleTraceIds().get(0));
    }
}

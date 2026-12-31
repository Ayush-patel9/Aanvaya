package dev.releaselens.pipeline;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class PythonAnalysis {
    private static final Set<String> DECISIONS = Set.of("REGRESSION_DETECTED", "NO_REGRESSION_DETECTED", "INCONCLUSIVE");
    private final EvidenceHttp http;
    private final String baseUrl;

    PythonAnalysis(EvidenceHttp http, @Value("${releaselens.analysis.url:}") String baseUrl) {
        this.http = http;
        this.baseUrl = baseUrl.replaceFirst("/+$", "");
    }

    boolean enabled() {
        return !baseUrl.isBlank();
    }

    JsonNode compare(JsonNode telemetry, Object rules) {
        JsonNode result = http.post(URI.create(baseUrl + "/v1/compare"), Map.of("telemetry", telemetry, "rules", rules));
        if (!DECISIONS.contains(result.path("status").asString(""))) {
            throw new EvidenceHttp.Unavailable("Python analysis returned an invalid decision");
        }
        return result;
    }

    List<RootCauseWorker.Candidate> rank(List<RootCauseWorker.Candidate> candidates, boolean useModel) {
        JsonNode order = http.post(URI.create(baseUrl + "/v1/rank"),
                Map.of("candidates", candidates, "useModel", useModel)).path("order");
        if (!order.isArray() || order.size() != candidates.size()) {
            throw new EvidenceHttp.Unavailable("Python analysis returned an invalid ranking");
        }
        var seen = new HashSet<Integer>();
        var ranked = new ArrayList<RootCauseWorker.Candidate>();
        for (JsonNode value : order) {
            int index = value.asInt(-1);
            if (!value.isIntegralNumber() || !value.canConvertToInt()
                    || index < 0 || index >= candidates.size() || !seen.add(index)) {
                throw new EvidenceHttp.Unavailable("Python analysis returned an invalid candidate index");
            }
            ranked.add(candidates.get(index));
        }
        return ranked;
    }
}

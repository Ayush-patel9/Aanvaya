package dev.releaselens.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "releaselens.pipeline.role", havingValue = "rca")
class XgboostRanker {
    private final List<Tree> trees;
    private final String modelVersion;

    XgboostRanker(ObjectMapper json, @Value("${releaselens.pipeline.rca-model}") String modelPath) throws IOException {
        if (modelPath.isBlank()) {
            trees = List.of();
            modelVersion = "";
            return;
        }
        try (var input = Files.newInputStream(Path.of(modelPath))) {
            byte[] bytes = input.readNBytes(2_000_001);
            if (bytes.length > 2_000_000) throw new IllegalArgumentException("RCA model exceeds 2 MB");
            JsonNode model = json.readTree(bytes);
            var nodes = model.path("trees");
            modelVersion = model.path("modelVersion").asString("");
            if (model.path("schemaVersion").asInt(0) != 1 || modelVersion.isBlank()
                    || !nodes.isArray() || nodes.size() == 0 || nodes.size() > 500) {
                throw new IllegalArgumentException("Invalid RCA model metadata");
            }
            trees = nodes.valueStream().map(node -> parse(node, 0)).toList();
        }
    }

    boolean enabled() {
        return !trees.isEmpty();
    }

    String version() {
        return modelVersion;
    }

    double score(int baseline, int release, boolean errorSignal) {
        float[] features = {baseline, release, release - baseline, errorSignal ? 1 : 0};
        double margin = trees.stream().mapToDouble(tree -> tree.predict(features)).sum();
        return 1 / (1 + Math.exp(-margin));
    }

    private static Tree parse(JsonNode node, int depth) {
        if (depth > 12) throw new IllegalArgumentException("RCA model tree is too deep");
        if (node.isNumber() && Double.isFinite(node.asDouble())) return new Leaf(node.asDouble());
        var feature = node.path("feature");
        var threshold = node.path("threshold");
        if (!feature.isIntegralNumber() || feature.asInt() < 0 || feature.asInt() > 3
                || !threshold.isNumber() || !Float.isFinite((float) threshold.asDouble())) {
            throw new IllegalArgumentException("Invalid RCA tree split");
        }
        return new Split(feature.asInt(), (float) threshold.asDouble(),
                parse(node.path("yes"), depth + 1), parse(node.path("no"), depth + 1));
    }

    private interface Tree {
        double predict(float[] features);
    }

    private record Leaf(double value) implements Tree {
        public double predict(float[] features) {
            return value;
        }
    }

    private record Split(int feature, float threshold, Tree yes, Tree no) implements Tree {
        public double predict(float[] features) {
            return (features[feature] < threshold ? yes : no).predict(features);
        }
    }
}

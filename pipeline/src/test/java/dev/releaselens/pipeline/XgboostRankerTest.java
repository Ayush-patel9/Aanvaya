package dev.releaselens.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class XgboostRankerTest {
    @TempDir Path directory;

    @Test
    void scoresPortableTreesOnBothSidesOfTheirSplit() throws Exception {
        Path model = directory.resolve("model.json");
        Files.writeString(model, """
                {"schemaVersion":1,"modelVersion":"test-v1","trees":[
                  {"feature":2,"threshold":3,"yes":-1,"no":1},
                  {"feature":3,"threshold":1,"yes":0,"no":0.5}
                ]}
                """);
        var ranker = new XgboostRanker(new ObjectMapper(), model.toString());
        assertEquals("test-v1", ranker.version());
        assertEquals(1 / (1 + Math.exp(1)), ranker.score(2, 4, false), 1e-9);
        assertEquals(1 / (1 + Math.exp(-1.5)), ranker.score(2, 5, true), 1e-9);
    }

    @Test
    void rejectsConfiguredIncompatibleArtifactsAndAllowsNoModel() throws Exception {
        var json = new ObjectMapper();
        assertFalse(new XgboostRanker(json, "").enabled());
        Path model = directory.resolve("invalid.json");
        Files.writeString(model, "{\"schemaVersion\":2,\"modelVersion\":\"test\",\"trees\":[1]}");
        assertThrows(IllegalArgumentException.class, () -> new XgboostRanker(json, model.toString()));
    }
}

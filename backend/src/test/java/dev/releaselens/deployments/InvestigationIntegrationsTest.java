package dev.releaselens.deployments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class InvestigationIntegrationsTest {
    @Test
    void prefersLangGraphAndPreservesTheBriefContract() throws Exception {
        var json = new ObjectMapper();
        var submitted = new AtomicReference<JsonNode>();
        var reply = new AtomicReference<>("{\"model\":\"graph-model\",\"text\":\"Check telemetry [telemetry].\"}");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/v1/brief", exchange -> {
                try (exchange) {
                    submitted.set(json.readTree(exchange.getRequestBody()));
                    var body = reply.get().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var service = new InvestigationIntegrations(json, "", base, "direct-model", base);
            var evidence = Map.<String, Object>of("deploymentId", "release", "telemetry", Map.of("status", "COLLECTED"));
            var brief = service.brief(evidence, List.of("prior"));
            assertEquals("graph-model", brief.model());
            assertEquals("Check telemetry [telemetry].", brief.text());
            assertEquals(List.of("prior"), brief.historicalDeploymentIds());
            assertEquals(json.valueToTree(evidence), submitted.get());

            reply.set("{\"model\":\"graph-model\"}");
            assertEquals(502, assertThrows(ResponseStatusException.class, () -> service.brief(evidence, List.of()))
                    .getStatusCode().value());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void submitsBoundedEvidenceToOllamaAndPreservesSourceIds() throws Exception {
        var json = new ObjectMapper();
        var submitted = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/api/chat", exchange -> {
                try (exchange) {
                    submitted.set(json.readTree(exchange.getRequestBody()));
                    var body = "{\"message\":{\"content\":\"Check the failing operation.\"}}"
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            var service = new InvestigationIntegrations(json, "",
                    "http://127.0.0.1:" + server.getAddress().getPort(), "local-test", "");
            var brief = service.brief(Map.of("deploymentId", "release"), List.of("prior"));
            assertEquals("Check the failing operation.", brief.text());
            assertEquals(List.of("prior"), brief.historicalDeploymentIds());
            assertEquals("local-test", submitted.get().path("model").asString());
            assertFalse(submitted.get().path("stream").asBoolean());
            assertEquals("release", json.readTree(submitted.get().at("/messages/1/content").asString())
                    .path("deploymentId").asString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void postsTheIssueToTheBoundRepository() throws Exception {
        var json = new ObjectMapper();
        var payload = new AtomicReference<JsonNode>();
        var authorization = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/repos/owner/project/issues", exchange -> {
                try (exchange) {
                    authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    payload.set(json.readTree(exchange.getRequestBody()));
                    var body = "{\"number\":42}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(201, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            var service = new InvestigationIntegrations(json, "test-token", "", "", "",
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            var issue = service.publish("owner/project", "Release regression", "Deployment evidence");
            assertEquals("https://github.com/owner/project/issues/42", issue.url());
            assertEquals("Bearer test-token", authorization.get());
            assertEquals("Release regression", payload.get().path("title").asString());
            assertEquals("Deployment evidence", payload.get().path("body").asString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requiresConfigurationBeforeCallingOllama() {
        var service = new InvestigationIntegrations(new ObjectMapper(), "", "", "", "");
        assertFalse(service.issuesEnabled());
        assertEquals(503, assertThrows(ResponseStatusException.class, () -> service.brief(Map.of(), List.of()))
                .getStatusCode().value());
    }
}

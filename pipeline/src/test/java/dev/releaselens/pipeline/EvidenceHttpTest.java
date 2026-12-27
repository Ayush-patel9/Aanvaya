package dev.releaselens.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class EvidenceHttpTest {
    @Test
    void acceptsJsonObjectsAndEnforcesTheResponseBudget() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/ok", exchange -> {
                try (exchange) {
                    byte[] payload = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                }
            });
            server.createContext("/over-limit", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, 0);
                    byte[] chunk = new byte[8_192];
                    for (int index = 0; index <= 512; index++) {
                        exchange.getResponseBody().write(chunk);
                    }
                }
            });
            server.start();
            var http = new EvidenceHttp(new ObjectMapper());
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals("ok", http.get(base.resolve("/ok"), "").path("status").asString());
            assertEquals("Upstream response exceeded 4 MiB", assertThrows(EvidenceHttp.Unavailable.class,
                    () -> http.get(base.resolve("/over-limit"), "")).getMessage());
        } finally {
            server.stop(0);
        }
    }
}

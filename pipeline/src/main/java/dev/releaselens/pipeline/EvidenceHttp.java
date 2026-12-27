package dev.releaselens.pipeline;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class EvidenceHttp {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;

    EvidenceHttp(ObjectMapper json) {
        this.json = json;
    }

    JsonNode get(URI uri, String token) {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header("User-Agent", "ReleaseLens");
        if (!token.isBlank()) {
            request.header("Authorization", "Bearer " + token);
        }
        try {
            var response = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new Unavailable(uri.getHost() + " returned HTTP " + response.statusCode());
            }
            if (response.body().length > 4 * 1024 * 1024) {
                throw new Unavailable("Upstream response exceeded 4 MiB");
            }
            return json.readTree(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Evidence request interrupted", interrupted);
        } catch (HttpTimeoutException failure) {
            throw new Unavailable("Request to " + uri.getHost() + " timed out");
        } catch (IOException failure) {
            throw new Unavailable("Request to " + uri.getHost() + " failed (" + failure.getClass().getSimpleName() + ")");
        } catch (JacksonException failure) {
            throw new Unavailable(uri.getHost() + " returned invalid JSON");
        }
    }

    static class Unavailable extends RuntimeException {
        Unavailable(String reason) {
            super(reason);
        }
    }
}

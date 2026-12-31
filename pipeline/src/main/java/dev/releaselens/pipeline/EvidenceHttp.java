package dev.releaselens.pipeline;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class EvidenceHttp {
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final int REQUEST_TIMEOUT_SECONDS = 5;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    EvidenceHttp(ObjectMapper json) {
        this.json = json;
    }

    JsonNode get(URI uri, String token) {
        return exchange(uri, token, HttpRequest.BodyPublishers.noBody(), "GET");
    }

    JsonNode post(URI uri, Object body) {
        return exchange(uri, "", HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)), "POST");
    }

    private JsonNode exchange(URI uri, String token, HttpRequest.BodyPublisher body, String method) {
        String host = uri.getHost() == null ? "unknown" : uri.getHost();
        CircuitBreaker breaker = breakers.computeIfAbsent(host,
                ignored -> new CircuitBreaker(5, Duration.ofSeconds(15)));
        if (!breaker.allowCall()) {
            throw new Unavailable("Circuit breaker open for " + host);
        }
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                .header("Accept", "application/json")
                .header("User-Agent", "ReleaseLens");
        if (!token.isBlank()) {
            request.header("Authorization", "Bearer " + token);
        }
        if ("POST".equals(method)) request.header("Content-Type", "application/json");
        var pending = client.sendAsync(request.method(method, body).build(), info -> info.statusCode() == 200
                ? new BoundedBody() : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            var response = pending.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                if (response.statusCode() >= 500) breaker.recordFailure();
                else breaker.recordSuccess();
                throw new Unavailable(host + " returned HTTP " + response.statusCode());
            }
            var result = json.readTree(response.body());
            if (result == null || !result.isObject()) {
                breaker.recordFailure();
                throw new Unavailable("Upstream returned no JSON object");
            }
            breaker.recordSuccess();
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            breaker.recordFailure();
            throw new IllegalStateException("Evidence request interrupted", interrupted);
        } catch (ExecutionException failure) {
            breaker.recordFailure();
            // HttpClient can wrap a body subscriber's failure in an IOException.
            for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof Unavailable unavailable) throw unavailable;
            }
            throw new Unavailable("Request to " + host + " failed");
        } catch (TimeoutException timeout) {
            breaker.recordFailure();
            throw new Unavailable("Request to " + host + " timed out");
        } catch (JacksonException failure) {
            breaker.recordFailure();
            throw new Unavailable(host + " returned invalid JSON");
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long bytes;

        public CompletionStage<byte[]> getBody() {
            return body.getBody();
        }

        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        public void onNext(List<ByteBuffer> chunk) {
            for (ByteBuffer buffer : chunk) {
                bytes += buffer.remaining();
                if (bytes > MAX_BODY_BYTES) {
                    body.onError(new Unavailable("Upstream response exceeded 4 MiB"));
                    subscription.cancel();
                    return;
                }
            }
            body.onNext(chunk);
        }

        public void onError(Throwable error) {
            body.onError(error);
        }

        public void onComplete() {
            body.onComplete();
        }
    }

    static class Unavailable extends RuntimeException {
        Unavailable(String reason) {
            super(reason);
        }
    }
}

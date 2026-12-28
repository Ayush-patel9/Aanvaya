# Scalability Guide

Aanvaya scales horizontally across both its HTTP API and background evidence workers using shared PostgreSQL/Redis state, Kafka consumer groups, Envoy load balancing, circuit breakers, and HTTP idempotency keys.

## 1. Horizontal Scaling & Stateless Servers

The API keeps **no session, cache, rate-limit, idempotency, or job state in JVM memory**:

- Sessions and API keys live in PostgreSQL (`user_sessions`, `api_keys`).
- Rate-limit counters and response caches live in Redis (with graceful fallback when Redis is stopped).
- Idempotency locks and queued jobs live in PostgreSQL (`idempotency_keys`, `background_jobs`).
- Every HTTP response includes `X-Served-By: <instanceId>` (from `HOSTNAME` or `RELEASELENS_SCALABILITY_INSTANCE_ID`) so load-balancer distribution can be verified directly.
- Query `GET /api/v1/system/status` to inspect `instanceId`, `stateless`, circuit breaker snapshots, job queue counts, and rolling API latency metrics.

Use [compose.scale.yaml](../compose.scale.yaml) to run multiple replicas:

```sh
RELEASELENS_API_REPLICAS=3 \
  docker compose \
  -f compose.yaml -f compose.observability.yaml -f compose.kafka.yaml \
  -f compose.pipeline.yaml -f compose.edge.yaml -f compose.scale.yaml \
  up -d --build
```

## 2. Envoy Load Balancing

[deploy/envoy.yaml](../deploy/envoy.yaml) sits in front of the scaled `api` service with:

- **Load balancing**: `lb_policy: ROUND_ROBIN` with `STRICT_DNS` refresh (`dns_refresh_rate: 5s`).
- **Active health checks**: HTTP probes against `/actuator/health/readiness` every `5s` (`healthy_threshold: 1`, `unhealthy_threshold: 3`).
- **Outlier detection**: Ejects failing API replicas after `5` consecutive `5xx` responses (`base_ejection_time: 15s`, `max_ejection_percent: 50`).
- **Proxy circuit breakers**: Bounded `max_connections` (`1024`), `max_pending_requests` (`1024`), `max_requests` (`2048`), and `max_retries` (`64`).
- **Safe retries**: Up to 2 automatic retries on `GET` requests for `connect-failure,refused-stream,reset` with Brotli compression preserved.

Validate changes locally with Envoy:

```sh
docker run --rm -v "$PWD/deploy/envoy.yaml:/etc/envoy/envoy.yaml:ro" \
  envoyproxy/envoy:v1.40.1 --mode validate -c /etc/envoy/envoy.yaml
```

## 3. Durable Background Job Queue

`background_jobs` (`V13__scalability_idempotency_and_job_queue.sql`) provides a PostgreSQL-backed queue shared safely across all API replicas:

- Workers claim due jobs atomically using `FOR UPDATE SKIP LOCKED`.
- Leases (`locked_by`, `locked_until`) automatically reclaim jobs if an API instance crashes mid-execution.
- Failed jobs retry with exponential backoff up to `max_attempts`, then transition to `DEAD_LETTER`.
- Optional `deduplicationKey` prevents duplicate active (`PENDING`/`RUNNING`) jobs of the same `jobType`.

| Endpoint | Role | Behavior |
| --- | --- | --- |
| `POST /api/v1/jobs` | `ADMIN` / `OPERATOR` | Enqueues a job (`202 Accepted` with `Location`) |
| `GET /api/v1/jobs` | Authenticated | Lists jobs (optional `status`, `limit`, `offset`) |
| `GET /api/v1/jobs/stats` | Authenticated | Returns counts by status (`pending`, `running`, `completed`, `failed`, `deadLetter`) |
| `GET /api/v1/jobs/{jobId}` | Authenticated | Reads a single job |
| `POST /api/v1/jobs/{jobId}/retry` | `ADMIN` / `OPERATOR` | Resets a `FAILED` or `DEAD_LETTER` job to `PENDING` |

## 4. Circuit Breakers

Both modules implement a 3-state circuit breaker (`CLOSED` → `OPEN` → `HALF_OPEN` → `CLOSED`) to prevent slow or failing upstreams from exhausting threads:

- **API (`dev.releaselens.resilience`)**: Separate breakers for `langgraph`, `ollama`, `github-issues`, and `rollback-webhook`. When `OPEN`, calls fail fast with `503 Service Unavailable`. Defaults: `failure-threshold: 5`, `open-duration-seconds: 15`, `half-open-success-threshold: 2`.
- **Pipeline (`dev.releaselens.pipeline.CircuitBreaker`)**: Per-host breakers inside `EvidenceHttp` (Prometheus, Tempo, GitHub). When `OPEN`, workers record `Unavailable` immediately so jobs enter backoff retry instead of blocking.

Inspect API breaker states live via `GET /api/v1/system/status`.

## 5. HTTP Idempotency Keys

Send `Idempotency-Key: <1–128 chars matching [A-Za-z0-9._:-]>` on `POST`, `PUT`, or `PATCH` requests under `/api/v1/**` (excluding `/api/v1/auth/login` and `/api/v1/auth/logout`).

Keys are stored in PostgreSQL (`idempotency_keys`) scoped by `(principal, method, path, idempotencyKey)` with a SHA-256 hash of the request body:

| Scenario | Response |
| --- | --- |
| Same key + same payload (already completed) | Cached status, content type, and body with `X-Idempotency-Replayed: true` |
| Same key + different payload | `422 Unprocessable Content` |
| Same key while original request is still running | `409 Conflict` with `Retry-After: 1` |
| Handler returns `5xx` or throws | Lock is released so clients can safely retry |
| Invalid header format | `400 Bad Request` |

Records expire after `RELEASELENS_IDEMPOTENCY_TTL_HOURS` (default `24`).

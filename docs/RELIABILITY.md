# Reliability Guide

Aanvaya builds reliability around automated backups, structured logging, explicit layered timeouts, automatic rollback policies, p95 latency monitoring, and automated integration tests.

## 1. Automated PostgreSQL Backups & Verified Restore

Use [compose.backup.yaml](../compose.backup.yaml) to run a scheduled backup sidecar alongside PostgreSQL:

```sh
docker compose -f compose.yaml -f compose.backup.yaml up -d
```

- **[scripts/backup-postgres.sh](../scripts/backup-postgres.sh)**: Runs compressed `pg_dump --format=custom`, verifies the archive with `pg_restore --list`, atomically renames into place, writes a `.sha256` checksum, and prunes backups older than `BACKUP_RETENTION_DAYS` (default `7`). Runs every `BACKUP_INTERVAL_SECONDS` (default `86400`).
- **[scripts/restore-postgres.sh](../scripts/restore-postgres.sh)**: Verifies the SHA-256 checksum before executing `pg_restore --clean --if-exists`.

```sh
POSTGRES_PASSWORD=... ./scripts/restore-postgres.sh /backups/releaselens-20261227T120000Z.dump
```

Both scripts are POSIX `/bin/sh` compatible so they run directly inside `postgres:16-alpine`.

## 2. Structured Logging & Request Correlation

- Spring Boot emits structured JSON logs on stdout (`logging.structured.format.console: logstash`, override with `RELEASELENS_LOG_FORMAT`).
- `RequestLoggingFilter` validates incoming `X-Request-Id` headers against `^[A-Za-z0-9._:-]{1,128}$` (replacing invalid or CRLF log-injection attempts with a fresh UUID), echoes `X-Request-Id` and `X-Response-Time-Ms`, populates MDC (`requestId`, `instanceId`, `httpMethod`, `httpPath`, `principal`, `httpStatus`, `durationMs`), and clears MDC in `finally`.

## 3. Layered Timeouts

Every layer enforces bounded execution times so hung connections cannot cascade:

| Layer | Timeout | Source |
| --- | --- | --- |
| Envoy edge proxy | `95s` route / `30s` per-try GET / `2s` connect | [deploy/envoy.yaml](../deploy/envoy.yaml) |
| Tomcat | `10s` connection / `30s` keep-alive | `application.yaml` |
| Spring MVC async | `90s` | `application.yaml` |
| Transactions | `30s` | `application.yaml` |
| Hikari / PostgreSQL | `3s` pool borrow / `5s` connect / `15s` socket / `15s` `statement_timeout` | `application.yaml` |
| Redis | `500ms` connect and read | `application.yaml` |
| Upstream AI / GitHub / webhooks | `5s` connect / `15s`–`80s` read / `5s` rollback webhook | `InvestigationIntegrations`, `AutoRollbackService` |

Timeouts raised by JDBC or query execution map to `504 Gateway Timeout` (`ProblemDetail`) via `ApiErrors.java`. API responses advertise `X-Api-Timeout-Ms`.

## 4. Auto Rollbacks

Rollback policies and audit events are stored in `rollback_policies` and `rollback_events` (`V14__reliability_auto_rollbacks.sql`).

| Endpoint | Role | Behavior |
| --- | --- | --- |
| `PUT /api/v1/projects/{projectId}/rollback-policies` | `ADMIN` / `OPERATOR` | Configures `enabled`, `maxErrorRate`, `maxP95LatencyMs`, `cooldownMinutes`, and optional `webhookUrl` |
| `GET /api/v1/projects/{projectId}/rollback-policies` | Authenticated | Lists configured policies |
| `GET /api/v1/projects/{projectId}/rollback-events` | Authenticated | Lists rollback evaluation audit history |
| `POST /api/v1/projects/{projectId}/deployments/{deploymentId}/rollback/evaluate` | `ADMIN` / `OPERATOR` | Evaluates observed error rate & p95 latency against policy |

When a breach occurs outside the cooldown window, `AutoRollbackService` selects the previous healthy deployment for the same target, persists the audit event (`TRIGGERED`, `WEBHOOK_SENT`, `WEBHOOK_FAILED`, `SKIPPED_COOLDOWN`, or `SKIPPED_NO_BASELINE`), and optionally dispatches an `HMAC-SHA256`-signed webhook (`X-Aanvaya-Signature`) protected by a circuit breaker.

For CI/CD post-deploy gating, run [scripts/auto-rollback-check.sh](../scripts/auto-rollback-check.sh):

```sh
API_URL=http://127.0.0.1:8080 \
API_TOKEN="$RELEASELENS_ADMIN_TOKEN" \
MAX_P95_MS=500 \
MAX_ERROR_RATE=0.05 \
ROLLBACK_COMMAND="./scripts/rollback.sh" \
./scripts/auto-rollback-check.sh
```

## 5. Monitor p95 Latency & Alerting

- **Live in-process snapshot**: `LatencyMetrics` tracks a bounded rolling window of the last 1,024 `/api/v1/**` requests and exposes `p50Ms`, `p95Ms`, `p99Ms`, `maxMs`, `errorRate`, and `totalTimeouts` on `GET /api/v1/system/status`.
- **Prometheus histograms**: `application.yaml` enables `http.server.requests` histograms, `0.5/0.95/0.99` percentiles, and SLO buckets (`50ms`–`5s`).
- **Alerting rules** ([observability/alerts.yaml](../observability/alerts.yaml)):
  - Recording rules: `aanvaya:http_request_duration_seconds:p95`, `aanvaya:http_request_duration_seconds:p99`, `aanvaya:http_error_rate:5m`
  - Alerts: `AanvayaHighP95Latency` (> 500ms for 5m), `AanvayaCriticalP95Latency` (> 2s for 2m), `AanvayaHighErrorRate` (> 2% for 5m)
- **Grafana dashboard**: Auto-provisioned from [observability/grafana/dashboards/aanvaya-reliability.json](../observability/grafana/dashboards/aanvaya-reliability.json).

Validate alert rules locally:

```sh
docker run --rm --entrypoint promtool \
  -v "$PWD/observability/alerts.yaml:/etc/prometheus/alerts.yaml:ro" \
  prom/prometheus:v3.5.1 check rules /etc/prometheus/alerts.yaml
```

## 6. Testing & Verification

| Suite | Command | Covers |
| --- | --- | --- |
| Backend & pipeline Maven reactor | `mvn -B -ntp verify` | Security (Argon2id, RBAC, API keys, CSRF, rate limits), scalability (circuit breakers, idempotency, instance header), reliability (`LatencyMetrics`, `RequestLoggingFilter`, `504`/`503` mapping, rollback validation), integrations, worker ranking |
| Operator console | `node --test tests/console/*.test.mjs` | Escaping, search, views, API client, dependency graph |
| End-to-end smoke check | `bash scripts/pipeline-smoke.sh` | Full Docker Compose stack with Postgres, Kafka, Redis, Envoy, Prometheus, Tempo, Grafana, LangGraph, and recovery paths |

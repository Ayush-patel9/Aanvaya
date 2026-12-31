# Repository Architecture & Structure

This document maps the Aanvaya repository layout, backend and worker packages, database migrations, and Docker Compose overlays.

## Directory Layout

```text
Aanvaya/
├── backend/                     # Spring Boot 4 / Java 21 API & static console
│   ├── console-ui/              # React investigation evidence components
│   ├── src/main/java/dev/releaselens/
│   │   ├── access/              # Argon2id auth, API keys, sessions, RBAC, rate limiting, CSRF, ApiErrors
│   │   ├── catalog/             # Projects, services, environments, ingestion tokens
│   │   ├── deployments/         # Deployment history, outbox publisher, webhooks, investigations, rules
│   │   ├── reliability/         # Structured request logging, latency metrics, auto-rollbacks
│   │   ├── resilience/          # 3-state circuit breaker & registry
│   │   └── scalability/         # Distributed idempotency keys, background job queue, instance status
│   ├── src/main/resources/
│   │   ├── application.yaml     # Default config, timeouts, rate limits, Prometheus histograms
│   │   ├── db/migration/        # Versioned Flyway SQL migrations (V1–V15)
│   │   └── static/console/      # Same-origin operator console and React integration
│   └── src/test/java/           # Unit & integration tests (Security, Scalability, Reliability, Integrations)
├── pipeline/                    # Spring Boot / Java 21 evidence & analysis workers
│   ├── src/main/java/dev/releaselens/pipeline/
│   │   ├── CircuitBreaker.java  # Per-host upstream circuit breaker for worker HTTP calls
│   │   ├── EvidenceHttp.java    # Bounded, timeout-guarded HTTP client with circuit breaking
│   │   ├── EvidenceJobs.java    # FOR UPDATE SKIP LOCKED durable worker loop with retries
│   │   └── *Worker.java         # Telemetry, changes, investigation, regression, RCA, dependency, knowledge
│   └── src/test/java/           # Pipeline unit tests
├── ai/                          # Python release analysis and LangGraph briefs
├── .github/workflows/           # CI, browser smoke, release publishing, deployment reporting
├── deploy/
│   └── envoy.yaml               # Edge proxy: Brotli, round-robin LB, outlier detection, health checks
├── observability/
│   ├── prometheus.yaml          # Scrape config + rule_files wiring
│   ├── alerts.yaml              # p95/p99 recording rules and latency/error-rate alerts
│   ├── otel-collector.yaml      # OpenTelemetry Collector config
│   ├── tempo.yaml               # Grafana Tempo trace storage config
│   └── grafana/                 # Provisioned datasources & Aanvaya Reliability dashboard
├── scripts/
│   ├── backup-postgres.sh       # Atomic compressed pg_dump + SHA-256 + retention pruning
│   ├── restore-postgres.sh      # Checksum-verified pg_restore
│   ├── auto-rollback-check.sh   # Post-deploy readiness + p95/error-rate rollback gate
│   ├── pipeline-smoke.sh        # End-to-end Docker Compose smoke test runner
│   └── verify-pipeline.py       # Smoke test verification suite
├── pilot/                       # Phase 1 pilot workload, fixtures, and evaluation harness
├── tests/console/               # Node test suite for the operator console JS modules
└── docs/                        # Architecture, security, scalability, reliability, and pipeline guides
```

## Flyway Migrations (`backend/src/main/resources/db/migration/`)

| Version | Migration | Adds |
| --- | --- | --- |
| `V1` | `V1__release_catalog.sql` | `projects`, `services`, `environments`, `deployments` |
| `V2` | `V2__github_webhooks.sql` | GitHub webhook bindings |
| `V3` | `V3__deployment_outbox.sql` | Transactional deployment outbox |
| `V4` | `V4__investigation_pipeline.sql` | `pipeline_runs`, `pipeline_evidence`, `investigations` |
| `V5` | `V5__regression_and_knowledge.sql` | Regression evidence & full-text knowledge graph |
| `V6` | `V6__recover_pending_regression_jobs.sql` | Pending regression job recovery |
| `V7` | `V7__root_cause_analysis.sql` | RCA evidence and trace hypotheses |
| `V8` | `V8__dependencies_and_evaluations.sql` | Dependency graph & candidate evaluation reviews |
| `V9` | `V9__advanced_investigations.sql` | Kafka receipts, briefs, GitHub issue links, rule snapshots |
| `V10` | `V10__evidence_retry_diagnostics.sql` | `last_error` retry diagnostics |
| `V11` | `V11__deployment_cache_revision.sql` | Cache invalidation revision counter |
| `V12` | `V12__security_users_api_keys_sessions.sql` | `users` (Argon2id), `user_sessions`, `api_keys` |
| `V13` | `V13__scalability_idempotency_and_job_queue.sql` | `idempotency_keys`, `background_jobs` |
| `V14` | `V14__reliability_auto_rollbacks.sql` | `rollback_policies`, `rollback_events` |
| `V15` | `V15__project_access_memberships.sql` | `project_memberships` (project-scoped operator access) |

## Docker Compose Overlays

Combine overlays from the repository root depending on your environment:

| File | Purpose |
| --- | --- |
| `compose.yaml` | Core PostgreSQL 16 database |
| `compose.observability.yaml` | API, OpenTelemetry Collector, Tempo, Prometheus (with alerts), Grafana (with dashboard) |
| `compose.kafka.yaml` | Kafka broker and topic initialization |
| `compose.pipeline.yaml` | Redis cache + all 7 evidence/analysis workers |
| `compose.ai.yaml` | Python comparison and candidate ranking, plus LangGraph briefs |
| `compose.edge.yaml` | Envoy edge proxy in front of the API (Brotli, LB, health checks, outlier detection) |
| `compose.scale.yaml` | Horizontal scaling overlay (multiple stateless API & worker replicas) |
| `compose.backup.yaml` | Scheduled PostgreSQL backup sidecar with SHA-256 verification and retention |

Example stack with the edge, scaling, and backup overlays. Follow the [pipeline setup](PIPELINE.md#run-the-stack) to configure Python analysis and a model endpoint.

```sh
docker compose \
  -f compose.yaml \
  -f compose.observability.yaml \
  -f compose.kafka.yaml \
  -f compose.pipeline.yaml \
  -f compose.edge.yaml \
  -f compose.scale.yaml \
  -f compose.backup.yaml \
  up -d --build
```

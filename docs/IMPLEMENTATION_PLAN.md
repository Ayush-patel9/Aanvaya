# Aanvaya implementation plan

The first milestone ends with a successful deployment report committed to PostgreSQL and available through the release-history API. An empty installation has an empty catalog and no generated release records.

The [Phase 1 pilot](PHASE_1_PILOT.md) covers the release-to-investigation workflow and its evaluation. Live integration remains tracked below.

## 1. Establish the core backend

- [x] Add one Java 21 Spring Boot backend with catalog, deployment, and access-control packages.
- [x] Set up PostgreSQL 16 with persistent local storage and a Compose health check.
- [x] Apply a versioned Flyway migration at API startup and fail startup if the schema cannot be initialized.
- [x] Keep credentials outside version control and document both Compose and native PostgreSQL startup.
- [x] Expose liveness for the API process and readiness for its PostgreSQL connection.

**Exit check** — Start against an empty database, verify the migration, then restart the API and read the same schema.

## 2. Register projects and deployment targets

- [x] Register a named project with a unique slug and a GitHub repository.
- [x] Register service and environment keys within the project.
- [x] Provide deterministic, bounded list endpoints and project lookup by ID.
- [x] Require an administrator bearer token for catalog and release-history operations.
- [x] Return a project-scoped ingestion token at creation and rotation. Store its digest and require the new token after rotation.

**Exit check** — Register a full target through the API. Verify that a project token has no catalog access and cannot submit to another project.

## 3. Record actual deployments

- [x] Accept a normalized report from the deployment job after successful rollout. Require the registered repository, service, environment, stable rollout ID, version, full commit SHA, and rollout time.
- [x] Verify that the report matches the project's registered repository and target.
- [x] Persist the normalized record with a unique provider ID scoped to project, service, and environment.
- [x] Return `201` for a new record, `200` for a matching retry, and `409` for a changed payload under the same identity.
- [x] List project deployments in reverse deployment-time order and allow filtering by service and environment.
- [x] Read a deployment by ID and resolve its previous deployment within the same target.

**Exit check** — Race identical requests against PostgreSQL and verify a single committed row. Deliver an older deployment after a newer one and verify the comparison pointer. Reuse a rollout ID in a different environment and verify both deployments exist.

## 4. Verify and hand off

- [x] Run the build and check the Compose configuration.
- [x] Exercise the HTTP flow against real PostgreSQL and verify catalog, token, validation, retry, conflict, and read behavior.
- [x] Verify deployment history survives restart and readiness reflects database availability.
- [x] Document the API contract, caller retry behavior, and credential setup.

Verification used PostgreSQL 16.15 in a separate local database. Twelve concurrent submissions produced one deployment and eleven matching replays. The verification database was removed after the API and database restart checks.

## 5. Connect GitHub and the telemetry stack

- [x] Add Java 21 GitHub Actions CI and a reusable workflow to submit deployment reports.
- [x] Accept authenticated GitHub deployment webhooks and deduplicate successful status deliveries.
- [x] Add dedicated Prometheus scrape authentication and OpenTelemetry trace export.
- [x] Supply a local Collector and Prometheus Compose configuration.
- [ ] Connect a live repository webhook or deployment workflow to a reachable Aanvaya HTTPS endpoint. [Issue #1](https://github.com/Ayush-patel9/Aanvaya/issues/1)
- [ ] Confirm the telemetry tags of the first monitored application match its release records.

A disposable Compose stack verified signed webhook intake, replay deduplication, secret rotation, and metrics access. Prometheus scraped the API and read an application metric sent through the Collector. The Collector also received API traces.

## 6. Stream deployment events

- [x] Store new deployments and their outbox entries atomically.
- [x] Provide a local Kafka broker and versioned deployment topic.
- [x] Publish pending deployments with acknowledgement and retry.
- [x] Document event fields, delivery semantics, and local setup.

Verification used a disposable PostgreSQL and Kafka stack. The API accepted a deployment during a broker outage and a replay left one outbox entry. After the broker restarted, the publisher delivered the event and PostgreSQL recorded the acknowledgement.

## 7. Run the Java investigation pipeline

- [x] Consume deployment events and persist one investigation run per deployment.
- [x] Collect Prometheus observations and GitHub commit comparisons in separate worker processes.
- [x] Assemble terminal evidence into a report and expose its status through the API.
- [x] Cache completed responses in Redis with a PostgreSQL fallback.

A disposable Compose stack processed two releases through Kafka. The first produced a partial report because it had no baseline. The second combined Prometheus observations with a GitHub commit comparison. The API served the same report from PostgreSQL after Redis stopped.

## 8. Regression and knowledge foundation

- [x] Add a durable regression evidence job with minimum traffic and absolute 5xx increase thresholds.
- [x] Assemble the regression result into reports and preserve `INCONCLUSIVE` when evidence is insufficient.
- [x] Persist searchable investigation documents and a project-scoped deployment/service/environment/commit graph.
- [x] Expose authenticated PostgreSQL full-text retrieval and graph read endpoints.
- [ ] Add vector embeddings and semantic retrieval after selecting an embedding provider and retention policy.
- [x] Add Tempo trace evidence and ranked trace-operation hypotheses. [Issue #2](https://github.com/Ayush-patel9/Aanvaya/issues/2)
- [x] Add RCA candidate review and project evaluation metrics.
- [x] Provision Grafana data sources and include observed service dependencies in investigations.
- [ ] Backfill deployments recorded before the outbox migration. [Issue #3](https://github.com/Ayush-patel9/Aanvaya/issues/3)
- [x] Define operator identities and roles (`ADMIN`, `OPERATOR`, `VIEWER`, `METRICS`). [Issue #4](https://github.com/Ayush-patel9/Aanvaya/issues/4)
- [ ] Define TLS termination and production ingress limits before an external rollout.


## 9. Release console and advanced investigations

- [x] Serve a same-origin console with live project data, searchable deployment history, investigation evidence, dependency graphs, and evaluation metrics.
- [x] Compare 5xx rates using a two-proportion test and evaluate p95 latency against project rules.
- [x] Record Kafka receipts and link earlier confirmed incidents for the same deployment target.
- [x] Support optional Ollama briefs, XGBoost ranking, and operator-confirmed GitHub issue creation.
- [x] Delegate regression comparisons and candidate ranking to the Python analysis service when enabled.
- [x] Add cited LangGraph drafts and React rollout comparison, ranked candidate, and brief panels.
- [x] Add paginated deployment queries, debounced search, responsive loading and empty states, and an edge Brotli overlay.
- [x] Publish separate API and pipeline packages in versioned GitHub releases.

See the [investigation and operator guide](PIPELINE.md) for configuration and troubleshooting.

## 10. Security, scalability, and reliability

- [x] Add Argon2id password authentication, server-managed API keys, RBAC, Redis-backed rate limiting, secure `HttpOnly` cookies, CSRF protection, and security headers. See [SECURITY.md](SECURITY.md).
- [x] Add horizontal scaling overlay (`compose.scale.yaml`), stateless instance tracking, Envoy load balancing with active health checks and outlier detection, durable background job queue (`background_jobs`), 3-state circuit breakers, and HTTP `Idempotency-Key` support. See [SCALABILITY.md](SCALABILITY.md).
- [x] Add automated PostgreSQL backups and checksum-verified restore (`compose.backup.yaml`), structured JSON logging with sanitized `X-Request-Id`, layered API/DB timeouts, auto-rollback policies and signed webhook dispatcher, p95 latency tracking with Prometheus alerts and Grafana dashboard, and integration tests. See [RELIABILITY.md](RELIABILITY.md).

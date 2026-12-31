# Aanvaya high-level design

Aanvaya connects production behavior to the deployment that preceded it. Developers should be able to see what shipped, compare behavior around a release, and follow the evidence behind a suspected cause.

The core API provides a durable deployment history. A project administrator registers a GitHub repository, its services, and its environments. A deployment job submits the release metadata after a successful rollout. Aanvaya records it in PostgreSQL and exposes it through the API.

## System boundaries

| Component | Responsibility | Delivery |
| --- | --- | --- |
| Aanvaya core API | Own projects, services, environments, deployment intake, and release history | Java 21 and Spring Boot API |
| PostgreSQL | Persist releases, pending work, evidence, and investigations | Shared database |
| Python analysis | Compare before and after metrics and order trace candidates using worker-supplied evidence | Internal service enabled by the AI overlay |
| LangGraph and Ollama | Generate a draft from named sources and validate citation keys before saving | Optional, requested from the investigation page |
| Redis | Cache finished investigation responses | Optional read cache in the pipeline stack |
| GitHub and GitHub Actions | Supply the repository, commit, release identity, and rollout timestamp | Signed deployment webhooks and reusable reporting workflow |
| OpenTelemetry Collector | Receive OTLP traces and metrics from the API and monitored applications | Tempo trace export and Prometheus metrics export |
| Prometheus | Scrape and retain API and application metrics | Local Compose integration |
| Grafana | Inspect traces and Prometheus metrics in Explore | Provisioned local Compose service |
| Tempo | Retain and query traces from monitored applications | Local Compose integration |
| Telemetry worker | Consume deployments, schedule evidence jobs, and compare HTTP request and 5xx counts in Prometheus | Spring Boot worker |
| Changes worker | Compare baseline and deployment commits in GitHub and store changed files and a source link | Spring Boot worker |
| Investigation worker | Assemble terminal evidence into a persisted report | Spring Boot worker |
| Regression worker | Evaluate 5xx increases and p95 latency against the rules captured for each run | Spring Boot worker |
| RCA worker | Rank operations with increased sampled error or slow spans after a detected regression | Spring Boot worker |
| Dependency worker | Materialize observed service calls from Tempo traces into each investigation | Spring Boot worker |
| Knowledge worker | Index reports for lexical retrieval and materialize deployment relationships | Spring Boot worker |
| Kafka | Deliver versioned deployment events to asynchronous consumers | Opt-in local broker and transactional outbox publisher |
| Developer interface | Display releases, comparisons, investigations, and confirmation feedback | Same-origin JavaScript console with bundled React investigation views |

The core API owns ingestion and release history. The workers run independently and coordinate through persisted jobs. The telemetry worker acknowledges Kafka events after PostgreSQL creates the pipeline run and its jobs. The API serves finished investigations through a cache with a PostgreSQL fallback. See the [pipeline guide](PIPELINE.md).

## Deployment flow

```mermaid
sequenceDiagram
    participant Admin as Project administrator
    participant CI as GitHub or Actions
    participant API as Aanvaya core API
    participant DB as PostgreSQL
    participant Publisher as Outbox publisher
    participant Kafka as Kafka
    Admin->>API: Register project, service, and environment
    API->>DB: Store catalog and project credential digest
    CI->>API: Submit a signed webhook or authenticated deployment report
    API->>DB: Validate registration and insert deployment with outbox entry
    DB-->>API: Committed deployment or existing matching record
    API-->>CI: Acknowledge the committed deployment
    Publisher->>DB: Lock and read pending outbox entry
    Publisher->>Kafka: Publish deployment.recorded
    Kafka-->>Publisher: Acknowledge publication
    Publisher->>DB: Record publication time
    Admin->>API: Read release history
    API->>DB: Load releases and applicable previous deployment
    API-->>Admin: Persisted release metadata
```

Each deployment belongs to one registered project, service, and environment. Its source identity is scoped by those three keys and the provider. PostgreSQL enforces uniqueness under concurrent deliveries. A matching replay returns the original record. A changed payload under the same identity returns a conflict and preserves the original record.

Deployment time comes from the provider and is stored separately from ingestion time. A previous deployment is the latest strictly earlier record for the same target. Aanvaya resolves it at read time so that delayed arrivals can become the correct previous record. Deployment metadata is immutable.

## Access and data ownership

The core API owns its PostgreSQL schema. One configured administrator credential can manage the catalog, read investigations, and record hypothesis reviews. Each project has a separate, rotatable ingestion credential that only writes deployment metadata for that project. PostgreSQL stores a digest of the ingestion credential. Users can sign in with a session or use a server-managed API key. Project memberships scope access for non-global administrators. Public deployment requires an ingress and TLS configuration appropriate to the environment. See the [security guide](SECURITY.md).

GitHub webhooks authenticate with a project secret and bind to the registered repository identity and mapped service. The API uses a dedicated credential for the Prometheus scrape and stores webhook rotation nonces in PostgreSQL. The [integration guide](INTEGRATIONS.md) describes how to configure each caller.

Prometheus and Tempo own raw telemetry. GitHub owns source history. PostgreSQL stores structured evidence and references to source data. Metrics queries match the monitored project, service, environment, and release.

## Investigation workflow

The pipeline compares request counts, 5xx error rates, and p95 latency around a deployment. It combines those signals with commit changes and trace evidence. Optional integrations generate an Ollama brief or create a GitHub issue after operator confirmation. PostgreSQL full-text search and a project-scoped deployment graph provide the first knowledge retrieval layer. The RCA worker links ranked hypotheses to sampled Tempo traces. Semantic embeddings remain planned.

The Kafka publisher delivers new deployments from the transactional outbox. The telemetry worker deduplicates by the deployment UUID in PostgreSQL. See the [Kafka event contract and local setup](KAFKA.md).

The design follows sections 3, 5, 8, and 10 of the [original project blueprint](../ReleaseLens%20Aesthetic%20Complete%20Blueprint.pdf).

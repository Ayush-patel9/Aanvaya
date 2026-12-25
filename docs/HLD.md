# ReleaseLens high-level design

ReleaseLens connects production behavior to the deployment that preceded it. Developers should be able to see what shipped, compare behavior around a release, and follow the evidence behind a suspected cause.

The first milestone provides a durable deployment history. A project administrator registers a GitHub repository, its services, and its environments. A deployment job submits the release metadata after a successful rollout. ReleaseLens records it in PostgreSQL and exposes it through the API.

## System boundaries

| Component | Responsibility | Delivery |
| --- | --- | --- |
| ReleaseLens core API | Own projects, services, environments, deployment intake, and release history | First milestone, one Java 21 and Spring Boot deployable |
| PostgreSQL | Persist release metadata and eventually investigation results and evidence references | First milestone |
| GitHub and GitHub Actions | Supply the repository, commit, release identity, and rollout timestamp | Signed deployment webhooks and reusable reporting workflow |
| OpenTelemetry Collector | Receive OTLP traces and metrics from the API and monitored applications | Local trace logging and Prometheus metrics export |
| Prometheus | Scrape and retain API and application metrics | Local Compose integration |
| Tempo | Retain and query traces from monitored applications | Later integration |
| Analysis worker | Compare pre- and post-release metrics, flag candidate regressions, and rank suspicious trace paths | Later Python service once telemetry and comparison contracts are stable |
| Change analysis | Resolve commit ranges and collect code-change evidence | Later core module or worker task, depending on its execution requirements |
| Investigation worker | Assemble structured findings into an evidence-linked explanation | Later service when investigation runs have an independent lifecycle |
| Kafka | Deliver versioned deployment events to asynchronous consumers | Opt-in local broker and transactional outbox publisher |
| Developer interface | Display releases, comparisons, investigations, and confirmation feedback | Later client of the core API |

The core API can keep ingestion and release history in separate code modules while sharing a deployment transaction. Split ingestion into a deployable when its traffic, availability, or access requirements need independent operation. Start trace and regression analysis in one worker and split them only if they need different scaling or ownership. Add Redis if a specific cache or short-lived coordination need emerges.

## Deployment flow

```mermaid
sequenceDiagram
    participant Admin as Project administrator
    participant CI as GitHub or Actions
    participant API as ReleaseLens core API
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

Deployment time comes from the provider and is stored separately from ingestion time. A previous deployment is the latest strictly earlier record for the same target. ReleaseLens resolves it at read time so that delayed arrivals can become the correct previous record. Deployment metadata is immutable.

## Access and data ownership

The core API owns its PostgreSQL schema. One configured administrator credential can manage the catalog and read release history in the first milestone. Each project has a separate, rotatable ingestion credential that only writes deployment metadata for that project. PostgreSQL stores a digest of the ingestion credential. The first milestone is intended for local or trusted single-operator use. Public or multi-user operation requires an explicit identity, authorization, and ingress design.

GitHub webhooks authenticate with a project secret and bind to the registered repository identity and mapped service. The API uses a dedicated credential for the Prometheus scrape and stores webhook rotation nonces in PostgreSQL. The [integration guide](INTEGRATIONS.md) describes how to configure each caller.

Prometheus and Tempo own raw telemetry. GitHub owns source history. When the analysis workflow is added, PostgreSQL will store structured findings and references to source evidence. The analysis worker must use matching service, environment, and release identifiers when querying telemetry.

## Follow-on workflow

Once a release is recorded, a later analysis worker can compare a valid pre-release baseline with a sufficient post-release window. A detected change becomes a candidate regression linked to the deployment. Trace analysis and commit comparison then generate hypotheses. An investigation report should cite the evidence that supports or contradicts each hypothesis. Developers confirm or reject leads through the product.

The Kafka publisher delivers new deployments from the transactional outbox. Future analysis workers can consume the deployment topic and deduplicate by event ID. See the [Kafka event contract and local setup](KAFKA.md).

The design follows sections 3, 5, 8, and 10 of the [ReleaseLens project blueprint](../ReleaseLens%20Aesthetic%20Complete%20Blueprint.pdf).

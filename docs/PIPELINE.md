# Java backend pipeline

GitHub Actions and signed GitHub webhooks enter through the ReleaseLens API. PostgreSQL stores the deployment and outbox record together. The API publishes the outbox event to Kafka. Three Spring Boot worker processes collect evidence and build the investigation.

```mermaid
flowchart LR
    GitHub[GitHub or Actions] --> API[ReleaseLens API]
    API -->|Record deployment| PG[(PostgreSQL)]
    API -->|Publish outbox event| Kafka[(Kafka)]
    Kafka --> Telemetry[Telemetry worker]
    Telemetry -->|Create run and evidence jobs| PG
    Prometheus[(Prometheus)] -->|Request counts and 5xx rates| Telemetry
    PG -->|Changes job| Changes[Changes worker]
    GitHub -->|Compare commits| Changes
    Telemetry -->|Save metrics evidence| PG
    Changes -->|Save changes evidence| PG
    PG -->|Read terminal evidence| Investigation[Investigation worker]
    Investigation -->|Save report| PG
    PG -->|Read report| API
    API <-->|Cache completed report| Redis[(Redis)]
```

| Service | Responsibility |
| --- | --- |
| `api` | Owns the catalog, GitHub intake, deployment history, database migrations, Kafka publishing, and investigation reads. |
| `telemetry-worker` | Consumes deployment events, creates the investigation run and both evidence jobs, and queries Prometheus after the observation window. |
| `changes-worker` | Uses the baseline and deployment commit SHAs to fetch GitHub's commit comparison. Stores commit counts, up to 50 changed files, and a link to the full comparison. |
| `investigation-worker` | Assembles available evidence into a report once both jobs have finished. |

The workers run separately from the same Java 21 artifact. Each process enables its own role. PostgreSQL stores the jobs, evidence, and final reports. Redis caches final API responses for five minutes. The API can read PostgreSQL if Redis is empty or unavailable.

## Run the stack

Generate or load the local credentials described in the [README](../README.md), then run this from the repository root.

```sh
docker compose -f compose.yaml -f compose.observability.yaml \
  -f compose.kafka.yaml -f compose.pipeline.yaml up -d --build
```

The pipeline overlay enables outbox publishing and the Redis cache. It starts Redis on the Compose network and starts the workers after the API finishes its database migrations. The API remains on the loopback port set by `RELEASELENS_PORT`.

For private repositories, set `RELEASELENS_GITHUB_READ_TOKEN` to a credential with read access to repository contents. The workflow's ingestion token and the webhook signing secret are separate credentials. [GitHub commit comparison API](https://docs.github.com/en/rest/commits/commits#compare-two-commits)

## Read an investigation

After registering a project, service, and environment, record a deployment through the existing intake API or GitHub integration. Use the returned deployment ID with the administrator bearer token.

```text
GET /api/v1/projects/{projectId}/deployments/{deploymentId}/investigation
```

| Response | Meaning |
| --- | --- |
| `202 PENDING` | The deployment is queued or the evidence jobs are still running. |
| `200 COMPLETE` | Both evidence sources contributed data. |
| `200 PARTIAL` | At least one source returned no baseline, insufficient data, or an unavailable result. |
| `200 NOT_QUEUED` | The deployment predates outbox support. |
| `404` | There is no deployment with that ID in the requested project. |

The baseline is the latest earlier deployment for the same project, service, and environment when the run is created. Both jobs reuse that baseline. A matching Kafka redelivery reuses the existing run. Evidence requests that fail are retried before the report records that source as unavailable.

## Connect application telemetry

The worker reads the Prometheus counter `http_server_request_duration_seconds_count` by default. Set `RELEASELENS_REQUEST_COUNTER` if the monitored app exports a compatible counter under another name. Export HTTP response status as `http.response.status_code` and set these OpenTelemetry resource attributes.

| Attribute | Value |
| --- | --- |
| `releaselens.project.id` | Registered ReleaseLens project UUID |
| `service.name` | Registered service key |
| `deployment.environment.name` | Registered environment key |
| `service.version` | Version in the deployment record, or the commit SHA for native GitHub webhooks |

The Collector promotes resource attributes into Prometheus labels. The worker compares estimated request counts and server error rates from adjacent windows for the baseline and new versions. The window defaults to 300 seconds per side with a 30 second scrape delay. These can be configured with `RELEASELENS_OBSERVATION_WINDOW_SECONDS` and `RELEASELENS_SCRAPE_DELAY_SECONDS`. Reports provide evidence for investigation. Trace analysis, regression classification, and causal attribution remain separate milestones. [Prometheus HTTP query API](https://prometheus.io/docs/prometheus/latest/querying/api/)

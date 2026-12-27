# Java backend pipeline

GitHub Actions and signed GitHub webhooks enter through the ReleaseLens API. PostgreSQL stores the deployment and outbox record together. The API publishes the outbox event to Kafka. Independent Spring Boot workers collect evidence, classify rollout signals, assemble reports, and index project knowledge.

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
    PG -->|Telemetry evidence| Regression[Regression worker]
    Regression -->|Signal decisions| PG
    PG -->|Detected regression| RCA[RCA worker]
    Tempo[(Tempo)] -->|Matching spans| RCA
    RCA -->|Save hypotheses| PG
    Tempo -->|Deployment traces| Dependencies[Dependency worker]
    Dependencies -->|Save observed service calls| PG
    PG -->|Read terminal evidence| Investigation[Investigation worker]
    Investigation -->|Save report| PG
    PG -->|Completed report| Knowledge[Knowledge worker]
    Knowledge -->|Search documents and graph| PG
    PG -->|Read report| API
    API <-->|Cache completed report| Redis[(Redis)]
```

| Service | Responsibility |
| --- | --- |
| `api` | Owns the catalog, GitHub intake, deployment history, database migrations, Kafka publishing, and investigation reads. |
| `telemetry-worker` | Consumes deployment events, creates the investigation run and evidence jobs, and queries Prometheus after the observation window. |
| `changes-worker` | Uses the baseline and deployment commit SHAs to fetch GitHub's commit comparison. Stores commit counts, up to 50 changed files, and a link to the full comparison. |
| `regression-worker` | Tests for a significant 5xx increase and evaluates p95 latency against configurable thresholds after telemetry finishes. |
| `rca-worker` | Compares sampled error and slow spans in Tempo and ranks operations for review. |
| `dependency-worker` | Builds a directed graph from matched client and server spans in sampled deployment traces. |
| `investigation-worker` | Assembles telemetry, changes, regression, root cause, and dependency evidence after all jobs finish. |
| `knowledge-worker` | Persists searchable investigation documents and deployment, service, environment, and commit graph facts. |

The workers run separately from the same Java 21 artifact. Each process enables its own role. PostgreSQL stores jobs, evidence, reports, retrieval documents, and graph relations. Redis caches final API responses for five minutes. The API can read PostgreSQL if Redis is empty or unavailable.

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
| `200 PARTIAL` | Evidence was incomplete, inconclusive, or unavailable. Read each stage for its outcome. |
| `200 NOT_QUEUED` | The deployment predates outbox support. |
| `404` | There is no deployment with that ID in the requested project. |

The baseline is the latest earlier deployment for the same project, service, and environment when the run is created. All evidence stages use that baseline. New reports include the baseline and release versions, commit SHAs, and deployment times. A matching Kafka redelivery reuses the existing run. Evidence requests that fail are retried before the report records that source as unavailable. The investigation API and console expose pending stages, due times, and retry reasons. At assembly, the pipeline checks the baseline snapshot against current deployment history and records ambiguity if late arrivals or overlapping observation windows prevent a reliable comparison. See the [Phase 1 pilot](PHASE_1_PILOT.md).

## Regression decisions

Set `RELEASELENS_REGRESSION_MINIMUM_REQUESTS` (default `100`) for each observation window. The 5xx signal flags an increase when it reaches `RELEASELENS_REGRESSION_ERROR_RATE_INCREASE` (default `0.02`, or two percentage points) and passes a one-sided pooled two-proportion z test at α = 0.05. A material increase with an expected count below five in any cell yields an inconclusive 5xx result. The report records the method, measured increase, and z score when the approximation applies. The test uses Prometheus counter estimates and assumes independent observations. Treat the result as a rollout signal because retries and changes in traffic mix can also affect rates. [NIST two-proportion test](https://www.itl.nist.gov/div898/handbook/prc/section3/prc33.htm)

The latency signal compares p95 estimated from classic Prometheus histogram buckets. A latency regression must meet both `RELEASELENS_REGRESSION_LATENCY_RELATIVE_INCREASE` (default `0.25`) and `RELEASELENS_REGRESSION_LATENCY_ABSOLUTE_INCREASE_SECONDS` (default `0.05`). Either signal can flag a regression. The p95 rule uses effect-size thresholds. Missing evidence for either signal still allows the other to reach a decision, and both inconclusive signals produce an inconclusive report. The worker waits for telemetry to finish, including its retries, before evaluating either signal.

After report assembly, the knowledge worker indexes it in PostgreSQL full-text search and creates project-scoped deployment, service, environment, and commit nodes with deployment relations. Authenticated endpoints are `GET /api/v1/knowledge/search?projectId={uuid}&q={text}` and `GET /api/v1/knowledge/graph?projectId={uuid}`. Retrieval currently uses lexical PostgreSQL search over recorded evidence. Vector embeddings and richer trace/change graph edges remain future work.

## Connect application telemetry

The worker reads the Prometheus counter `http_server_request_duration_seconds_count` by default. Set `RELEASELENS_REQUEST_COUNTER` if the monitored app exports a compatible counter under another name. Export HTTP response status as `http.response.status_code` and set these OpenTelemetry resource attributes.

| Attribute | Value |
| --- | --- |
| `releaselens.project.id` | Registered ReleaseLens project UUID |
| `service.name` | Registered service key |
| `deployment.environment.name` | Registered environment key |
| `service.version` | Version in the deployment record, or the commit SHA for native GitHub webhooks |

Set these attributes on the **deployed application** that emits HTTP metrics and traces. For example, set the following values on the `checkout` workload in production, replacing the project UUID and version with the values registered in ReleaseLens.

```sh
export OTEL_SERVICE_NAME=checkout
export OTEL_RESOURCE_ATTRIBUTES="releaselens.project.id=$RELEASELENS_PROJECT_ID,deployment.environment.name=production,service.version=$RELEASE_VERSION"
```

Assign distinct telemetry versions to distinct commits. If consecutive deployments share a version label but have different commits, the comparison reports `AMBIGUOUS_VERSION` because their requests share the same label.

The Collector promotes resource attributes into Prometheus labels. The worker compares estimated request counts and server error rates from adjacent windows for the baseline and new versions. The window defaults to 300 seconds per side with a 30 second scrape delay. These can be configured with `RELEASELENS_OBSERVATION_WINDOW_SECONDS` and `RELEASELENS_SCRAPE_DELAY_SECONDS`. Reports provide evidence for investigation. For p95, export classic histogram buckets for the same HTTP requests and labels. Set `RELEASELENS_LATENCY_BUCKET` to override `http_server_request_duration_seconds_bucket`. [Prometheus histogram quantiles](https://prometheus.io/docs/prometheus/latest/querying/functions/#histogram_quantile) [Prometheus HTTP query API](https://prometheus.io/docs/prometheus/latest/querying/api/)

## Root cause analysis

The Collector sends OTLP traces to Tempo. Use the same project, service, environment, and version resource attributes on traces and metrics. Tempo keeps local traces for 72 hours.

The RCA worker waits for the regression result. For a 5xx regression it searches matched spans marked with OpenTelemetry error status. For a latency regression it searches matched spans at least `RELEASELENS_RCA_SLOW_SPAN_MILLIS` long (500 ms by default). It ranks operations by the increase in sampled matching trace counts and includes up to five release trace IDs per hypothesis. The search limits each window and signal to 50 traces and ten matched spans per trace, so these counts describe the returned sample. Review the trace IDs alongside the GitHub changes stored in the same investigation. [Tempo search API](https://grafana.com/docs/tempo/latest/api_docs/#search)

The investigation's `rootCauseAnalysis` field returns `HYPOTHESES_FOUND`, `INSUFFICIENT_TRACE_EVIDENCE`, `NOT_APPLICABLE`, `INCONCLUSIVE`, or `UNAVAILABLE`. Trace service failures use the pipeline's normal evidence retries. Existing completed investigations retain their original reports.

## Service dependencies and RCA evaluation

The investigation's `dependencyGraph` shows directed service calls observed in up to 20 Tempo traces during the release window. An edge requires a client span and its direct server child across two services. Both services must tag their spans with the same project and environment. Each edge includes observed calls, distinct trace counts, and example trace IDs. The graph reflects the sampled calls for one deployment window. The Tempo lookup allows for traces that began earlier or arrived late, and the worker checks each span timestamp against the exact window.

To review a ranked RCA candidate, send `PUT /api/v1/projects/{projectId}/deployments/{deploymentId}/investigation/evaluation/{rank}` with the administrator bearer token. The rank starts at 1 and refers to the candidate's position in `rootCauseAnalysis.candidates`. The JSON body accepts a `verdict` of `CONFIRMED`, `REJECTED`, or `UNSURE` and an optional `note`. Sending a second verdict at the same rank updates that review. Read the reviews with `GET` on the same URL without `/{rank}`.

`GET /api/v1/projects/{projectId}/evaluation` reports review coverage and first-ranked candidate confirmation. The confirmation rate divides confirmed first-ranked candidates by first-ranked candidates with a confirmed or rejected verdict. Rates with zero denominators are returned as null.

# Deployment investigation pipeline

GitHub Actions and signed GitHub webhooks enter through the Aanvaya API. PostgreSQL stores the deployment and outbox record together. The API publishes the outbox event to Kafka. Independent Spring Boot workers collect evidence, classify rollout signals, assemble reports, and index project knowledge.

```mermaid
flowchart LR
    GitHub[GitHub or Actions] --> API[Aanvaya API]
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
    Regression <-->|Compare release windows| Python[Python analysis]
    Regression -->|Signal decisions| PG
    PG -->|Detected regression| RCA[RCA worker]
    Tempo[(Tempo)] -->|Matching spans| RCA
    RCA <-->|Order trace candidates| Python
    RCA -->|Save hypotheses| PG
    Tempo -->|Deployment traces| Dependencies[Dependency worker]
    Dependencies -->|Save observed service calls| PG
    PG -->|Read terminal evidence| Investigation[Investigation worker]
    Investigation -->|Save report| PG
    PG -->|Completed report| Knowledge[Knowledge worker]
    Knowledge -->|Search documents and graph| PG
    PG -->|Read report| API
    API <-->|Cache completed report| Redis[(Redis)]
    API <-->|Generate cited brief on request| LangGraph[LangGraph and Ollama]
    API -->|Save brief| PG
    API -->|Evidence and saved brief| Console[Console with React investigation views]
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

The workers run separately from the same Java 21 artifact. Each process enables its own role. PostgreSQL stores jobs, evidence, reports, retrieval documents, and graph relations. Redis caches completed investigation responses for five minutes and the newest 100 unfiltered deployments per project for one minute. The deployment cache keeps one extra row to detect a next page. The pipeline Compose stack enables both caches. Set `RELEASELENS_DEPLOYMENT_CACHE_ENABLED=false` to disable deployment caching in that stack, or set it to `true` with `REDIS_HOST` and `REDIS_PORT` for a native API connected to Redis.

Every newly recorded rollout advances its project's deployment revision in the same transaction as the deployment and outbox insert. Redis keys include that revision, so a subsequent request sees the new deployment even while the old key is still within its TTL. Search, filtered queries, and later pages read PostgreSQL directly. Cached reads also fall back to PostgreSQL when Redis is unavailable.

## Run the stack

Generate or load the local credentials described in the [README](../README.md), then run this from the repository root.

```sh
docker compose -f compose.yaml -f compose.observability.yaml \
  -f compose.kafka.yaml -f compose.pipeline.yaml up -d --build
```

For Python analysis and LangGraph briefs, set `RELEASELENS_OLLAMA_URL` to an Ollama server reachable by the containers and `RELEASELENS_OLLAMA_MODEL` to an installed model. Then include the AI overlay.

```sh
docker compose -f compose.yaml -f compose.observability.yaml \
  -f compose.kafka.yaml -f compose.pipeline.yaml -f compose.ai.yaml up -d --build
```

Open the console at `http://127.0.0.1:8080/` or use your configured API port. The [pilot guide](PHASE_1_PILOT.md) shows how to produce telemetry and submit a rollout.

The pipeline overlay enables outbox publishing and the Redis cache. It starts Redis on the Compose network and starts the workers after the API finishes its database migrations. The API remains on the loopback port set by `RELEASELENS_PORT`.

Compose restarts the telemetry worker if Kafka is temporarily unavailable while the consumer starts. During a broker outage, the API can still record deployments and their outbox entries. The publisher retries after Kafka returns.

For private repositories, set `RELEASELENS_GITHUB_READ_TOKEN` to a credential with read access to repository contents. The workflow's ingestion token and the webhook signing secret are separate credentials. [GitHub commit comparison API](https://docs.github.com/en/rest/commits/commits#compare-two-commits)

## Read an investigation

After registering a project, service, and environment, record a deployment through the existing intake API or GitHub integration. Use the returned deployment ID with the administrator bearer token.

```text
GET /api/v1/projects/{projectId}/deployments/{deploymentId}/investigation
```

| Response | Meaning |
| --- | --- |
| `202 PENDING` | The deployment is queued or the evidence jobs are still running. |
| `200 COMPLETE` | The report has the evidence required for a complete investigation. |
| `200 PARTIAL` | Evidence was incomplete, inconclusive, or unavailable. Read each stage for its outcome. |
| `200 NOT_QUEUED` | The deployment predates outbox support. |
| `404` | There is no deployment with that ID in the requested project. |

The baseline is the latest earlier deployment for the same project, service, and environment when the run is created. All evidence stages use that baseline. New reports include the baseline and release versions, commit SHAs, and deployment times. A matching Kafka redelivery reuses the existing run. Evidence requests that fail are retried before the report records that source as unavailable. The investigation API and console expose pending stages, due times, and retry reasons. At assembly, the pipeline checks the baseline snapshot against current deployment history and records ambiguity if late arrivals or overlapping observation windows prevent a reliable comparison. See the [Phase 1 pilot](PHASE_1_PILOT.md).

## Follow a deployment through the pipeline

```mermaid
flowchart TD
    Report["Request the deployment investigation"] --> Exists{"Deployment exists in this project?"}
    Exists -->|No| Missing["404 Deployment not found"]
    Exists -->|Yes| Ready{"Final report available?"}
    Ready -->|Yes| Final["200 COMPLETE or PARTIAL"]
    Ready -->|No| Queued{"Deployment has an outbox record?"}
    Queued -->|No| Old["200 NOT_QUEUED"]
    Queued -->|Yes| Pending["202 PENDING<br/>Retry-After: 10 seconds"]
    Pending --> Report
```

| What you see | Where to look |
| --- | --- |
| Pending before the observation window closes | Allow the window and scrape delay to elapse, then fetch the investigation again. |
| Pending after the observation window | Check API outbox publisher logs, Kafka and telemetry worker logs, and configuration for the [event topic](KAFKA.md). |
| Partial report | Read the individual evidence statuses. Confirm there is an earlier release for the same target and that Prometheus and Tempo can query the configured project, service, environment, and version. |
| Missing commit comparison | Check that both SHAs exist in the registered GitHub repository and that the read token can access it when private. |
| No observed service calls | Check for matching client and server spans in Tempo and confirm the monitored application uses the [required telemetry attributes](#connect-application-telemetry). |

## Regression decisions

Set `RELEASELENS_REGRESSION_MINIMUM_REQUESTS` (default `100`) for each observation window. The 5xx signal flags an increase when it reaches `RELEASELENS_REGRESSION_ERROR_RATE_INCREASE` (default `0.02`, or two percentage points) and passes a one-sided pooled two-proportion z test at α = 0.05. A material increase with an expected count below five in any cell yields an inconclusive 5xx result. The report records the method, measured increase, and z score when the approximation applies. The test uses Prometheus counter estimates and assumes independent observations. Treat the result as a rollout signal because retries and changes in traffic mix can also affect rates. [NIST two-proportion test](https://www.itl.nist.gov/div898/handbook/prc/section3/prc33.htm)

The latency signal compares p95 estimated from classic Prometheus histogram buckets. A latency regression must meet both `RELEASELENS_REGRESSION_LATENCY_RELATIVE_INCREASE` (default `0.25`) and `RELEASELENS_REGRESSION_LATENCY_ABSOLUTE_INCREASE_SECONDS` (default `0.05`). Either signal can flag a regression. The p95 rule uses effect-size thresholds. Missing evidence for either signal still allows the other to reach a decision, and both inconclusive signals produce an inconclusive report. The worker waits for telemetry to finish, including its retries, before evaluating either signal.

After report assembly, the knowledge worker claims up to 50 reports and writes their search documents, deduplicated entities, and graph edges in one SQL statement. Authenticated endpoints are `GET /api/v1/knowledge/search?projectId={uuid}&q={text}` and `GET /api/v1/knowledge/graph?projectId={uuid}`. Both accept `limit` and a nonnegative `offset`, and return `X-Has-More` for paging. A graph page includes only edges between nodes on that page. Retrieval currently uses lexical PostgreSQL search over recorded evidence. Vector embeddings and richer trace/change graph edges remain future work.

## Connect application telemetry

The worker reads the Prometheus counter `http_server_request_duration_seconds_count` by default. Set `RELEASELENS_REQUEST_COUNTER` if the monitored app exports a compatible counter under another name. Export HTTP response status as `http.response.status_code` and set these OpenTelemetry resource attributes.

| Attribute | Value |
| --- | --- |
| `releaselens.project.id` | Registered Aanvaya project UUID |
| `service.name` | Registered service key |
| `deployment.environment.name` | Registered environment key |
| `service.version` | Version in the deployment record, or the commit SHA for native GitHub webhooks |

Set these attributes on the **deployed application** that emits HTTP metrics and traces. For example, set the following values on the `checkout` workload in production, replacing the project UUID and version with the values registered in Aanvaya.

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

## Advanced investigations

Kafka keeps deployment intake separate from evidence collection. A consumed event records its topic partition, offset, time, and the project's active regression rules on the same run that creates evidence jobs. Replayed events reuse that run. Read the Kafka receipt and outbox publication time through the investigation's `/advanced` endpoint.

### Project regression rules

Use the administrator bearer token with `GET`, `PUT`, or `DELETE /api/v1/projects/{projectId}/regression-rules`. PUT replaces all four thresholds. DELETE restores the worker defaults. Changes apply as Kafka consumes subsequent deployments. Reports retain the thresholds used for that run.

```json
{
  "minimumRequests": 250,
  "errorRateIncrease": 0.03,
  "latencyRelativeIncrease": 0.25,
  "latencyAbsoluteIncreaseSeconds": 0.05
}
```

### Historical incidents and LLM briefs

Append `/advanced` to the investigation URL to retrieve up to five earlier deployments with a confirmed RCA candidate for the same project, service, and environment. The Investigations console links directly to each older report.

Set `RELEASELENS_OLLAMA_URL` to an Ollama server reachable by the API and `RELEASELENS_OLLAMA_MODEL` to an installed chat model. Use a local or otherwise trusted deployment if the evidence is sensitive. The console's **Generate brief** action calls `PUT .../investigation/brief`. It sends telemetry, regression decisions, trace hypotheses, and the returned historical incidents to Ollama. It saves the first completed brief, its model name, and historical deployment IDs. The model has no tools and its text is displayed as a draft for review. [Ollama chat API](https://docs.ollama.com/api/chat)

### Python release analysis

The AI Compose overlay configures the regression and RCA workers to call the internal Python service. The regression worker sends matched Prometheus measurements and the snapshotted rule set. The RCA worker collects Tempo evidence, computes any configured model scores, and sends the candidates to Python for ordering. Workers persist the returned decisions and ordering with the original evidence. Configured analysis service failures use the evidence jobs' existing retry and unavailable states. Deployments without the overlay can continue using the local Java engines.

The container build bundles React views for rollout comparisons, ranked hypothesis summaries, and saved briefs inside the investigation page. The surrounding console uses its existing JavaScript navigation and review forms. To include those views in a native Maven build, run `npm --prefix backend/console-ui ci` and `npm --prefix backend/console-ui run build` before packaging. Run any Maven clean step before generating the bundle, as the build writes into `backend/target/classes`. The [release guide](RELEASES.md) lists the complete sequence. See the [pipeline acceptance criteria](PIPELINE-ACCEPTANCE.md).

### LangGraph brief pipeline

Set `RELEASELENS_LANGGRAPH_URL` on the API to use the optional Python service for **Generate brief**. The Java API gathers evidence from the completed investigation and up to five confirmed incidents for the same target. The graph selects release metadata, aggregate metrics, regression decisions, ranked trace candidates, and prior incidents. It sends these records to Ollama as named sources, checks the returned citation keys against those sources, and formats the result for the existing brief panel.

```mermaid
flowchart LR
    Report["Completed report and confirmed incidents"] --> Ingest["Select and name evidence sources"]
    Ingest --> Draft["Draft structured brief with Ollama"]
    Draft --> Check{"Required fields and citation keys valid?"}
    Check -->|Yes| Save["API saves the brief for review"]
    Check -->|No| Error["API returns a generation error"]
```

For Compose, load the usual stack configuration and set `RELEASELENS_OLLAMA_MODEL` to a model installed on the reachable Ollama server. The overlay uses `http://host.docker.internal:11434` by default for Docker Desktop. Set `RELEASELENS_OLLAMA_URL` if your containers reach Ollama at a different address.

```sh
docker compose -f compose.yaml -f compose.observability.yaml \
  -f compose.kafka.yaml -f compose.pipeline.yaml -f compose.ai.yaml up -d --build
```

For a native setup, create a Python 3.11 or newer virtual environment. Run the service with the Ollama model configured, then set `RELEASELENS_LANGGRAPH_URL=http://127.0.0.1:8091` in the API process environment and restart it.

```sh
python3 -m venv .local/ai-venv
.local/ai-venv/bin/python -m pip install -r ai/requirements.txt
.local/ai-venv/bin/python ai/server.py
```

The service listens on loopback by default. Compose gives it an internal address on the project network. If generation fails, check model availability and Ollama reachability. The API saves only successful briefs. The graph checks citation membership. Read each cited source to verify the interpretation before acting. [LangGraph Graph API](https://docs.langchain.com/oss/python/langgraph/use-graph-api) · [Ollama structured outputs](https://docs.ollama.com/capabilities/structured-outputs)

### XGBoost RCA ranking

By default Aanvaya ranks trace hypotheses by the change in sampled trace counts. A trained XGBoost artifact can rerank those candidates. It uses baseline and release sample counts, their difference, and the signal type. The report records the scoring method, model version, and candidate scores.

Export confirmed and rejected reviews using the database owner or an approved read-only account. Keep the export local to the installation.

```sh
mkdir -p .local/rca
psql "$RELEASELENS_DATABASE_URL" -X -v ON_ERROR_STOP=1 -f scripts/rca/reviews.sql > .local/rca/reviews.csv
python -m pip install -r scripts/rca/requirements.txt
python scripts/rca/train.py .local/rca/reviews.csv .local/rca/rca-model.json --version reviews-v1
```

Training requires reviews from at least ten deployments. The newest deployments form a separate holdout. Both splits need confirmed and rejected examples. Review the holdout log loss and validate ranking quality on your incidents before activating the model. Mount the generated artifact read-only into the `rca-worker` with an override like the one below. Include the override after the pipeline Compose file when you start the stack. Recreate the worker after replacing the artifact. [XGBoost Python API](https://xgboost.readthedocs.io/en/stable/python/python_api.html)

```yaml
services:
  rca-worker:
    environment:
      RELEASELENS_RCA_MODEL: /models/rca-model.json
    volumes:
      - ./.local/rca/rca-model.json:/models/rca-model.json:ro
```

### GitHub issue creation

Set `RELEASELENS_GITHUB_ISSUES_TOKEN` to a token with Issues write permission on the registered repository. For a detected regression, the console asks for confirmation before calling `PUT .../investigation/github-issue`. The request sends the service, release, environment, and deployment ID to GitHub and links the created issue to the investigation. Repeated requests return the stored status or issue. If GitHub's response is uncertain, check the repository for the deployment ID before filing another issue. [GitHub issue creation API](https://docs.github.com/en/rest/issues/issues#create-an-issue)

## Security controls

The deployment consumer checks the Kafka routing key against the persisted deployment and requires an outbox record before creating evidence jobs. Evidence HTTP requests enforce a 4 MiB response limit during download and a five-second deadline. Knowledge graph responses include edges only when both endpoints are included in the returned nodes.

The Java tests cover bounded HTTP responses. The pipeline smoke check verifies normal Kafka processing and graph limits against a disposable stack. Security review covered application source and local integration checks. Production access controls and live integrations require deployment-specific verification.

## Developer tooling

The optional Codex skills used during development include writing plans, systematic debugging, verification before completion, frontend design, and security audit. Context Mode can reduce tool output retained in an agent session. These tools are installed per developer and are not required to run Aanvaya.

Run the project checks from the repository root.

```sh
mvn -B -ntp verify
node --test tests/console/*.test.mjs
bash scripts/pipeline-smoke.sh
```

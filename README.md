# Aanvaya

[![Backend CI](https://github.com/Ayush-patel9/Aanvaya/actions/workflows/backend.yml/badge.svg)](https://github.com/Ayush-patel9/Aanvaya/actions/workflows/backend.yml) [![Latest release](https://img.shields.io/github/v/release/Ayush-patel9/Aanvaya)](https://github.com/Ayush-patel9/Aanvaya/releases/latest)

Aanvaya connects successful GitHub deployments to the metrics, traces, and code changes that followed them. Use the console to see what shipped, identify rollout regressions, and review evidence for suspected causes.

```mermaid
flowchart LR
    GitHub["GitHub Actions or signed webhook"] --> API["Spring Boot API"]
    API --> Postgres[("PostgreSQL<br/>Release history and outbox")]
    Postgres --> Publisher["Outbox publisher"]
    Publisher --> Kafka["Kafka deployment events"]
    Kafka --> Workers["Java evidence and analysis workers"]
    Sources["Prometheus, Tempo, and GitHub"] --> Workers
    Workers <-->|Compare releases and rank candidates| Python["Python analysis"]
    Workers --> Reports[("PostgreSQL<br/>Evidence and investigations")]
    Reports --> API
    API --> Console["Aanvaya console with React investigation views"]
    API -. "Generate brief" .-> Graph["Python LangGraph and Ollama"]
    Graph -. "Validated draft" .-> API
```

Start with the core API and PostgreSQL to record releases. Enable the pipeline stack to collect evidence and score regressions. Connect the console to view your registered projects and recorded deployments.

The workers collect Prometheus metrics, Tempo traces, and GitHub changes. With the AI overlay enabled, Python compares the release windows and ranks suspicious trace operations. The workers persist evidence and investigations in PostgreSQL. The optional LangGraph service generates a cited draft on request. The console presents rollout comparisons, ranked hypotheses, and saved briefs.

| Start here | Use it to |
| --- | --- |
| [Core API setup](#run-locally) | Record and browse deployments with Java and PostgreSQL |
| [Full stack setup](docs/PIPELINE.md#run-the-stack) | Run Kafka, telemetry, Redis, and Python analysis with Docker Compose |
| [Pipeline acceptance](docs/PIPELINE-ACCEPTANCE.md) | Verify the browser journey, recovery paths, and staging rollout |
| [Releases and packages](docs/RELEASES.md) | Download JARs or build the React bundle from source |

| Guide | Use it to |
| --- | --- |
| [Documentation index](docs/README.md) | Browse every guide by task |
| [Repository architecture](docs/ARCHITECTURE.md) | Explore the directory layout, Java packages, Flyway migrations (`V1`–`V15`), and Compose overlays |
| [System design](docs/HLD.md) | Understand service boundaries, data ownership, and deployment intake |
| [Security guide](docs/SECURITY.md) | Configure Argon2id passwords, server-managed API keys, RBAC, rate limiting, and secure cookies |
| [Scalability guide](docs/SCALABILITY.md) | Scale horizontally behind Envoy, use the job queue, circuit breakers, and `Idempotency-Key` |
| [Reliability guide](docs/RELIABILITY.md) | Run automated backups, structured logs, timeouts, auto-rollbacks, and p95 monitoring |
| [GitHub and observability](docs/INTEGRATIONS.md) | Configure webhooks, CI reporting, credentials, and application telemetry |
| [Kafka event contract](docs/KAFKA.md) | Understand outbox delivery, replay, and event fields |
| [Investigation pipeline](docs/PIPELINE.md) | Run the workers, troubleshoot evidence, and enable [LangGraph briefs](docs/PIPELINE.md#langgraph-brief-pipeline) |
| [Phase 1 pilot](docs/PHASE_1_PILOT.md) | Run the instrumented workload, verify telemetry, and score the pilot |
| [Implementation plan](docs/IMPLEMENTATION_PLAN.md) | Track shipped capabilities and remaining work |
| [Maintainer guide](CONTRIBUTING.md) | Run checks and update the protected branch |

Download the API and worker JARs from the [latest release](https://github.com/Ayush-patel9/Aanvaya/releases/latest), or build both from source with `mvn -B -ntp verify`.

## Run locally

Use Java 21 or later, Maven, and PostgreSQL 16. Run the commands from the repository root. The first command creates credentials when `.env` is absent.

```sh
if [ ! -e .env ]; then
  (
    umask 077
    sed -e "s/^POSTGRES_PASSWORD=$/POSTGRES_PASSWORD=$(openssl rand -hex 32)/" \
        -e "s/^RELEASELENS_ADMIN_TOKEN=$/RELEASELENS_ADMIN_TOKEN=$(openssl rand -hex 32)/" \
        -e "s/^RELEASELENS_METRICS_TOKEN=$/RELEASELENS_METRICS_TOKEN=$(openssl rand -hex 32)/" \
        -e "s/^RELEASELENS_GITHUB_WEBHOOK_KEY=$/RELEASELENS_GITHUB_WEBHOOK_KEY=$(openssl rand -hex 32)/" \
        .env.example > .env
  )
fi
set -a
. ./.env
set +a
```

### Start PostgreSQL

For Docker Compose, start the database with this command.

```sh
docker compose up -d --wait postgres
```

Compose keeps PostgreSQL data in the `postgres-data` volume and publishes the database port on loopback.

With native PostgreSQL, use an existing database and owner role with the credentials in `.env`, or create a project-local cluster with the commands below. Set `POSTGRES_PORT` in `.env` to an available port before sourcing the file.

```sh
mkdir -p -m 700 .local
initdb -D .local/postgres --auth-local=peer --auth-host=scram-sha-256 --no-locale --encoding=UTF8
pg_ctl -D .local/postgres -l .local/postgres.log \
  -o "-h 127.0.0.1 -p $POSTGRES_PORT -k '$PWD/.local'" -w start
psql -X -v ON_ERROR_STOP=1 -h "$PWD/.local" -p "$POSTGRES_PORT" -d postgres <<'SQL'
\getenv db_user POSTGRES_USER
\getenv db_name POSTGRES_DB
\getenv db_password POSTGRES_PASSWORD
CREATE ROLE :"db_user" LOGIN PASSWORD :'db_password';
CREATE DATABASE :"db_name" OWNER :"db_user";
SQL
```

For an initialized native cluster, use the same `pg_ctl ... start` command when the server is stopped. The native data files and `.env` are ignored by Git.

### Start the API

```sh
mvn -f backend/pom.xml package
java -jar backend/target/releaselens-api-0.2.0.jar
```

Flyway applies the [versioned database migrations](backend/src/main/resources/db/migration) on startup. The API binds to loopback by default. Check readiness from a second terminal.

```sh
curl -fsS "http://127.0.0.1:${RELEASELENS_PORT:-8080}/actuator/health/readiness"
```

## API

Use `Authorization: Bearer <token>` and send JSON for requests with a body. The configured administrator token manages the catalog and reads deployment history. A separate ingestion token is returned at project creation and rotation. Store that token in the deployment workflow's secrets.

| Method and path | Credential | Behavior |
| --- | --- | --- |
| `GET /actuator/health/liveness` | Public | Reports that the API process is live |
| `GET /actuator/health/readiness` | Public | Reports whether the API can use PostgreSQL |
| `GET /actuator/prometheus` | Metrics token | Exposes API metrics in Prometheus format |
| `POST /api/v1/projects` | Admin | Creates a project with `slug`, `name`, and `repository` and returns its project record and ingestion token |
| `GET /api/v1/projects` | Admin | Lists projects by slug |
| `GET /api/v1/projects/{projectId}` | Admin | Reads a project |
| `POST /api/v1/projects/{projectId}/ingestion-token` | Admin | Rotates the project token and returns its replacement |
| `POST /api/v1/projects/{projectId}/github-webhook` | Admin | Configures or rotates the project's GitHub webhook |
| `POST /api/v1/projects/{projectId}/services` | Admin | Registers a service with JSON field `key` |
| `GET /api/v1/projects/{projectId}/services` | Admin | Lists registered service keys |
| `POST /api/v1/projects/{projectId}/environments` | Admin | Registers an environment with JSON field `key` |
| `GET /api/v1/projects/{projectId}/environments` | Admin | Lists registered environment keys |
| `POST /api/v1/ingest/projects/{projectId}/deployments` | Project ingestion token | Records a successful rollout |
| `POST /api/v1/ingest/projects/{projectId}/github` | GitHub signature | Records a successful GitHub deployment status |
| `GET /api/v1/projects/{projectId}/deployments` | Admin | Lists deployments by rollout time, latest first, with optional `serviceKey`, `environmentKey`, and `q` filters |
| `GET /api/v1/projects/{projectId}/deployments/activity` | Project reader | Returns the last 30 calendar days of deployment activity and up to four recent regressions. Pass an IANA `zone` to group by local dates. The default is UTC. |
| `GET /api/v1/projects/{projectId}/deployments/{deploymentId}` | Admin | Returns `deployment` and `previousDeploymentId` within the same target |
| `GET /api/v1/projects/{projectId}/investigations` | Project reader | Lists investigation summaries in rollout order. Repeat `deploymentId` up to 100 times to look up summaries for a specific set of deployments. |
| `GET /api/v1/projects/{projectId}/deployments/{deploymentId}/investigation` | Admin | Returns investigation evidence or its processing status |
| `GET /api/v1/projects/{projectId}/deployments/{deploymentId}/investigation/advanced` | Admin | Returns the Kafka receipt, confirmed historical incidents, and any saved brief or issue |
| `GET / PUT / DELETE /api/v1/projects/{projectId}/regression-rules` | Admin / Operator | Reads, replaces, or resets project regression thresholds |
| `GET /api/v1/auth/bootstrap-status`, `POST /api/v1/auth/bootstrap`, `POST /api/v1/auth/login` | Public | Checks initialization, creates initial Argon2id `ADMIN` user, or signs in with secure `HttpOnly` cookie |
| `GET /api/v1/auth/me`, `PUT /api/v1/auth/password`, `POST /api/v1/auth/logout` | Authenticated | Reads current profile, changes password, or revokes session |
| `POST / GET / DELETE /api/v1/api-keys` | Authenticated | Creates (secret shown once), lists, or revokes server-managed `anv_...` API keys |
| `POST / GET / PATCH / DELETE /api/v1/users` | Admin | Manages user accounts, roles (`ADMIN`, `OPERATOR`, `VIEWER`), and enabled status |
| `POST / GET /api/v1/jobs`, `GET /api/v1/jobs/stats`, `POST /api/v1/jobs/{jobId}/retry` | Authenticated / Operator | Enqueues, inspects, and retries durable background jobs |
| `GET /api/v1/system/status` | Authenticated | Reports `instanceId`, `stateless`, circuit breaker states, job queue stats, and live p50/p95/p99 latency |
| `PUT / GET /api/v1/projects/{projectId}/rollback-policies`, `GET .../rollback-events` | Admin / Operator | Configures and audits auto-rollback policies and decisions |
| `POST /api/v1/projects/{projectId}/deployments/{deploymentId}/rollback/evaluate` | Admin / Operator | Evaluates observed error rate and p95 latency against the rollback policy |

Send `Authorization: Bearer <token>`, `X-API-Key: <anv_key>`, or a session cookie (with `X-XSRF-TOKEN` on state-changing requests). See the [security guide](docs/SECURITY.md) for the RBAC matrix and rate-limit tiers, and the [scalability guide](docs/SCALABILITY.md) for `Idempotency-Key` support.

Catalog, deployment, and investigation summary lists accept `limit` from 1 to 100 and a nonnegative `offset`. The defaults are 50 items and offset 0, with 100 items for investigation summaries. The array response includes `X-Has-More: true` when another page exists. Advance `offset` by `limit` to request that page. Deployment search matches `q` anywhere in a service key, environment key, version, or commit SHA and is case-insensitive. Key fields accept lowercase letters, digits, and hyphens separating segments. A repository uses GitHub's `owner/name` format.

## Report a deployment from CI

Register the project and both target keys before connecting CI. After the rollout succeeds, set `ROLLOUT_ID`, `RELEASE_VERSION`, `DEPLOYED_COMMIT_SHA`, and `DEPLOYED_AT` from that rollout. The commit SHA must be full length and the timestamp must include a UTC offset. Reuse the same rollout metadata when delivery is retried.

```sh
set -eu
payload=$(jq -n \
  --arg repository "$GITHUB_REPOSITORY" \
  --arg serviceKey "$SERVICE_KEY" \
  --arg environmentKey "$ENVIRONMENT_KEY" \
  --arg externalDeploymentId "$ROLLOUT_ID" \
  --arg version "$RELEASE_VERSION" \
  --arg commitSha "$DEPLOYED_COMMIT_SHA" \
  --arg deployedAt "$DEPLOYED_AT" \
  '{$repository, $serviceKey, $environmentKey, $externalDeploymentId, $version, $commitSha, $deployedAt}')

curl --silent --show-error --fail-with-body --connect-timeout 5 --max-time 15 \
  --retry 4 --retry-max-time 60 \
  -H "Authorization: Bearer $RELEASELENS_INGESTION_TOKEN" \
  -H 'Content-Type: application/json' \
  --data "$payload" \
  "${RELEASELENS_BASE_URL%/}/api/v1/ingest/projects/$PROJECT_ID/deployments"
```

The first submission returns `201` with a `Location` header. A matching retry returns `200` and the same deployment ID. For replay comparison the API normalizes repository and commit casing and stores rollout timestamps in UTC at microsecond precision. Reusing a rollout ID with changed metadata for the same target returns `409`. Resolve conflicts before retrying. Invalid fields return `400`, missing or invalid credentials return `401`, and an unregistered target returns `404`.

The intake endpoint accepts the JSON contract above. A GitHub-hosted runner would need a reachable HTTPS endpoint. For local development, use the loopback API from the same machine.

## Release console

Open [localhost:8080](http://localhost:8080) after starting the API, or use the configured `RELEASELENS_PORT`. Sign in with an Argon2id username and password (or create the initial administrator account on first run), which establishes an `HttpOnly` session cookie with CSRF protection. You can also toggle to **Use API key or token instead** to connect with a server-managed `anv_...` API key or administrator token. The console serves its assets and calls the API on the same origin.

The console shows deployments, investigations, and evaluation results for the connected project. Use `⌘ K` or `Ctrl K` to find a screen or release. The [pipeline guide](docs/PIPELINE.md) covers the data collected by each worker and how to configure advanced investigations.

The console serves a compact WebP logo with an SVG fallback and lazy-loads the secondary logo. Enable the [Envoy edge overlay](docs/INTEGRATIONS.md#brotli-at-the-http-edge) to negotiate Brotli for eligible console assets and API reads.

## License

Aanvaya is a public source repository. Rights in its original code and documentation are reserved by the respective copyright holders. Commercial use requires separate permission from the relevant rights holders. See the [license notice](LICENSE.md) for GitHub and third-party terms.

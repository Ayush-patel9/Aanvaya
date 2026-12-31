# Contributing to Aanvaya

Open an issue to discuss a change or report a bug. Include a reproducible example, the expected behavior, and the relevant service or API route. Use the [implementation plan](docs/IMPLEMENTATION_PLAN.md) to find work that fits the current design.

## Run the checks

Build both Java 21 modules from the repository root.

```sh
mvn -B -ntp verify
```

Run the pipeline smoke check with Docker Compose, Python 3.11 or newer, Node.js 22 or newer, and OpenSSL available. Set `SMOKE_PYTHON` if `python3` points to an older interpreter.

```sh
bash scripts/pipeline-smoke.sh
```

The script creates a temporary Compose project. It verifies Brotli content negotiation, pagination, authenticated and signed deployment intake, outbox recovery after a Kafka outage, Prometheus and Tempo evidence, batched knowledge indexing, and Redis fallback. It uses local GitHub and Ollama fixtures to test commit evidence and the optional LangGraph brief, including citation rejection and model outage behavior. It removes its containers and volumes at exit. If a default check port is occupied, set the corresponding `SMOKE_API_PORT`, `SMOKE_POSTGRES_PORT`, `SMOKE_KAFKA_PORT`, `SMOKE_PROMETHEUS_PORT`, or `SMOKE_OTLP_PORT` before running it.

Run the console tests with Node.js 22 or newer.

```sh
node --test tests/console/*.test.mjs
```

## Update the protected branch

Create a branch from current `main`, commit your change, and open a pull request. GitHub requires the console checks and Java 21 build. Review the LangGraph and pipeline smoke results when changing the investigation path. Merge through GitHub after the required checks pass.

Update the README for startup changes and the matching guide, diagram, and acceptance checks for behavior changes. See the [release guide](docs/RELEASES.md) for package versioning and publishing.

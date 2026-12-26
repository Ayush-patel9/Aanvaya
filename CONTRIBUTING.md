# Contributing to ReleaseLens

Open an issue to discuss a change or report a bug. Include a reproducible example, the expected behavior, and the relevant service or API route. Use the [implementation plan](docs/IMPLEMENTATION_PLAN.md) to find work that fits the current design.

## Run the checks

Build both Java 21 modules from the repository root.

```sh
mvn -B -ntp verify
```

Run the pipeline smoke check with Docker Compose, Python 3, and OpenSSL available.

```sh
bash scripts/pipeline-smoke.sh
```

The script creates a temporary Compose project. It verifies deployment replay, Kafka delivery, worker reports, API access, Redis caching and fallback, and the authenticated Prometheus scrape. It also sends signed GitHub deployment events, versioned OTLP metrics, and Tempo traces to verify that a detected regression produces a reviewable investigation. It removes its containers and volumes at exit. If a default check port is occupied, set the corresponding `SMOKE_API_PORT`, `SMOKE_POSTGRES_PORT`, `SMOKE_KAFKA_PORT`, `SMOKE_PROMETHEUS_PORT`, or `SMOKE_OTLP_PORT` before running it.

Run the console tests with Node.js 22 or newer.

```sh
node --test tests/console/*.test.mjs
```

GitHub runs the console tests, script checks, Java build and pipeline smoke check on pull requests and pushes to `main`. Record the relevant verification and link the issue in your pull request.

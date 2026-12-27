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

GitHub runs the console checks, Java 21 build, and pipeline smoke test on `main`, maintenance branch pushes, and pull requests. The console and Java 21 checks must pass on the exact commit you push to `main`. Force pushes and deletion of `main` are disabled.

Create a branch such as `maintenance/update-docs` from current `main`. Commit the change there and push the branch to GitHub. After its checks pass, fast-forward `main` from the same tested commit.

```sh
git push -u origin maintenance/update-docs
gh run list --branch maintenance/update-docs --workflow backend.yml
git fetch origin main
git merge-base --is-ancestor origin/main HEAD && git push origin HEAD:main
```

If `main` advanced, rebase on current `main` and run CI on the resulting commit before trying again. Keep setup instructions in the README and service details in the linked guides. When behavior changes, update the matching diagram and verification steps in the same commit.

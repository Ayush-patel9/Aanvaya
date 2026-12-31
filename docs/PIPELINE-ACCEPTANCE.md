# Pipeline acceptance

A successful rollout must remain traceable from the deployment ID submitted by CI to the report shown to an authorized developer. A missing source or unavailable worker must appear as pending, partial, or inconclusive evidence where applicable. An investigation hypothesis needs review before it can be treated as a confirmed cause.

| Risk | Acceptance criterion | Automated coverage |
| --- | --- | --- |
| Lost or duplicate rollout | The first intake records a deployment. A matching replay returns the same ID. Kafka recovery processes the queued deployment and stores its evidence. | PostgreSQL and Kafka smoke test, outbox retry tests |
| Untrustworthy evidence | Healthy, elevated 5xx, elevated p95 latency, and missing telemetry produce their expected decisions. Python records its comparison and ranking in the saved report. The ranked operation links to its sampled trace. | Python tests, Java engine tests for Java-only installs, instrumented HTTP pilot |
| Misleading investigation | The brief is generated on demand from saved evidence. Invalid citations and model outages leave the source report intact. | LangGraph HTTP tests and model fixture |
| Broken developer journey | A developer can open a specific rollout, read the React comparison table, find the ranked operation and trace link, and see its saved brief. | Chromium against the same disposable stack as the workers |
| Unauthorized access | Missing credentials are rejected. Project-scoped readers and writers have different permissions. Deployment credentials cannot read investigation reports. | API and project access tests |
| Operational regression | Kafka, Prometheus, and Redis failure paths preserve recoverable work or expose the evidence gap. | Docker smoke test with service interruptions |

Run the dependency-free analysis tests with `python3 -m unittest discover -s ai -p 'test_analysis_engine.py'`. Run all Java tests with `mvn -B -ntp verify` and console unit tests with `node --test tests/console/*.test.mjs`.

For the full browser journey, install Playwright and Chromium at the repository root, then run `SMOKE_BROWSER=1 bash scripts/pipeline-smoke.sh`. The backend CI workflow runs this against PostgreSQL, Kafka, Prometheus, Tempo, Redis, Grafana, and LangGraph. Local fixtures represent GitHub and Ollama. The HTTP pilot records request outcomes and observed release behavior. It does not establish a production latency or capacity target.

## Staging acceptance

Use a staging repository with the reusable deployment workflow and a service instrumented with project, service, environment, and release labels. Record one healthy rollout and one controlled regression. Compare the stored deployment ID, versions, time window, and Prometheus counts with the console. Open the ranked Tempo trace, generate a brief, follow its citations, and record a verdict. Repeat the read with a project viewer and verify that project write permissions are enforced.

Have the service owner record expected requests per second, peak traffic, and latency and availability targets before running a production load test. Record the browser and viewport, build commit, deployment ID, expected and actual result, and relevant logs for each defect. Keep production credentials and sensitive telemetry out of issue reports.

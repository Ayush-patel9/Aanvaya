# Aanvaya Phase 1 pilot

## Run the synthetic pilot

Use Docker Compose v2, Python 3.11+, Node.js 22+, and OpenSSL at the repository root.

```sh
mkdir -p .local
SMOKE_PILOT_MANIFEST="$PWD/.local/phase1-synthetic-reports.json" bash scripts/pipeline-smoke.sh
python3 pilot/evaluate.py .local/phase1-synthetic-reports.json --window-seconds 60
```

The harness creates a disposable stack and removes its containers and volumes on exit. It drives real HTTP traffic through the fallback checkout and inventory workload. It uses synthetic deployment IDs and commit SHAs, a local GitHub comparison fixture, and real Prometheus and Tempo queries. The original signed webhook, Kafka, graph, knowledge, and Redis checks also run. The harness asserts one record on rollout replay and checks out-of-order delivery, overlapping windows, visible telemetry retries, retry exhaustion, and report stability.

The report manifest contains the API response for each of the five scenarios. Console tests cover the API client, retry display, trace links, and verdict forms. To inspect reports interactively, run the staging procedure against a local stack or connect to the smoke API on port 18086 before its disposable project shuts down. The smoke harness uses a generated token.

## Connect staging

1. Choose a staging workload that can sustain controlled request traffic, expose a reversible 5xx and latency fault, and make an observable downstream HTTP call. If none is available, start `pilot/workload.py` on a staging host using Python 3.11+. Run it under the staging host's ordinary process supervisor with a private loopback listener. Its health endpoint returns the running version and fault mode.
2. Register the actual GitHub repository and the workload's service and environment via the Aanvaya catalog API. Use the [integration guide](INTEGRATIONS.md) to set the project ingestion token as a GitHub Actions secret and supply a GitHub read token to the changes worker if the repository is private. Set the API's `RELEASELENS_GRAFANA_URL` to the browser-accessible Grafana base URL and provision the Tempo data source with UID `releaselens-tempo`.
3. For the fallback workload, export `RELEASELENS_PROJECT_ID`, `SERVICE_KEY` (default `checkout`), `ENVIRONMENT_KEY` (default `staging`), `RELEASE_VERSION`, `PILOT_MODE`, and `OTEL_EXPORTER_OTLP_ENDPOINT` (the Collector's base URL). Optionally supply `PILOT_OTLP_TOKEN`. Start `python3 pilot/workload.py`. The listener defaults to `127.0.0.1:18888`. It calls a separate loopback inventory HTTP listener on each checkout request.
4. Wire the existing [reusable reporting workflow](../.github/workflows/report-deployment.yml) to your rollout job with `needs: deploy`. Use the [calling job example](INTEGRATIONS.md#github-actions). Emit the real artifact SHA, unique version, stable rollout ID, and UTC completion time from the rollout system after its health check passes. Retry the reporting job with the same outputs. Use a reachable HTTPS Aanvaya API and use one reporting path per rollout. Preserve a link to each GitHub Actions run in the pilot record.
5. From the workload host, run `python3 pilot/load.py http://127.0.0.1:18888 --seconds 330` for a standard 300-second window. Adjust duration and scheduling so the baseline has traffic throughout the window immediately before each successor and the release has traffic throughout its own window. Keep routing and load constant. The driver sends 12 requests per second and uses `/checkout/fail` for one request in four. The `errors` mode returns 503 only on that route, and `latency` adds 650 ms in inventory for every call.
6. While traffic is flowing, run the preflight after at least two scrapes have elapsed.

   ```sh
   python3 pilot/preflight.py --prometheus "$PROMETHEUS_URL" --tempo "$TEMPO_URL" \
     --project "$RELEASELENS_PROJECT_ID" --service "$SERVICE_KEY" \
     --environment "$ENVIRONMENT_KEY" --version "$RELEASE_VERSION"
   ```

   The preflight queries positive HTTP counter increases, p95 from classic latency buckets, and a Tempo search followed by trace retrieval. It reports any missing or different values for the four identity tags on nearby series and traces. Run it a second time with a deliberately wrong version to exercise diagnostics. Its exit status is nonzero on a failed check. For authenticated query endpoints, set `PILOT_PROMETHEUS_TOKEN` and `PILOT_TEMPO_TOKEN` in the operator environment. In the local Compose stack, Prometheus defaults to loopback port 9090 and Tempo to port 3200.

## Run and score the staging scenarios

Use five distinct GitHub commits and version labels. Use the same target for the sequence. Space successful rollouts at least one full observation window apart. For the missing case, use the workload's `missing` mode or deliberately send too little traffic to measure either signal.

| Scenario | Workload mode | Expected decision | Known faulty operation |
| --- | --- | --- | --- |
| Baseline | `healthy` | `INCONCLUSIVE`, partial with no baseline | — |
| Healthy successor | `healthy` | `NO_REGRESSION_DETECTED` | — |
| 5xx fault | `errors` | `REGRESSION_DETECTED` from the error-rate signal | `inventory.reserve` |
| Latency fault | `latency` | `REGRESSION_DETECTED` from p95 | `inventory.reserve` |
| Missing telemetry | `missing` | `INCONCLUSIVE`, partial | — |

Connect the console with the administrator token and open each deployment's investigation. Check the release and baseline versions and SHAs, the GitHub compare destination and file list, matched request counts, error rates, p95 values, and the decision. For each fault, use **Open trace** to open Grafana Explore, confirm the expected operation, then save a verdict and reload the investigation to verify it persisted. For the healthy release, repeat the reporting job and verify the same deployment and investigation are shown. Confirm both counter and trace availability for the instrumented releases, and a failed preflight for the deliberate missing release.

Save the five investigation API responses. Create a JSON array containing one object per scenario with keys `scenario`, `expected`, `operation` (null for nonfaults), and `report` (the response object). Run `pilot/evaluate.py` with the same window length as the worker. Record the GitHub Actions links and whether the trace and saved verdict were verified. Keep live and synthetic manifests and results separate.

Evaluation counts a fault as detected if its report says `REGRESSION_DETECTED`. The healthy false-positive denominator consists of expected healthy decisions. The Top-1 and Top-3 denominators are **all known-fault cases**, including missing hypotheses and missed detections. Completion delay is the time from `deployedAt + observation window` to `completedAt`, measured in seconds.

## Diagnose incomplete work

The investigation's HTTP 202 response and the console show the outbox, Kafka consumer, evidence, or assembly phase. An evidence entry reports its due time, attempts, prerequisite, and last retry failure. An unblocked job becomes overdue after 60 seconds. Workers log evidence failures with the deployment ID and source. Missing counter observations get two further queries against the same fixed windows, and repeated upstream failures finish as unavailable.

The report retains the selected baseline snapshot. If recorded history at assembly shows a different predecessor, tied rollout timestamps, or another rollout in either window, the final report records the ambiguity and suppresses the regression decision and ranked hypotheses. A completed report stays immutable when a historical event arrives later. The console shows a notice if the current predecessor from deployment history differs from the stored baseline.

## Initial evaluation record

The synthetic run used checkout `35b50f0` with the Phase 1 changes, a 60-second observation window, a 30-second scrape delay, and the local GitHub comparison fixture.

| Scenario | Expected decision | Actual decision | Report | Faulty operation | Rank | Seconds after window close |
| --- | --- | --- | --- | --- | --- | ---: | ---: |
| Baseline | Inconclusive | Inconclusive | Partial | — | — | 31.105 |
| Healthy successor | No regression | No regression | Complete | — | — | 32.432 |
| 5xx fault | Regression | Regression | Complete | `inventory.reserve` | 1 | 31.749 |
| Latency fault | Regression | Regression | Complete | `inventory.reserve` | 1 | 32.083 |
| Missing telemetry | Inconclusive | Inconclusive | Partial | — | — | 76.991 |

Decisions matched in 5/5 scenarios. Fault detection was 2/2, healthy-release false positives were 0/1, Top-1 RCA was 2/2, and Top-3 RCA was 2/2. Both fault traces were retrievable through the provisioned Grafana Tempo data source, and the API saved and returned each confirmed verdict.

The Java 21 build, 10 console tests, Compose configuration validation, and end-to-end smoke harness passed. The smoke run verified duplicate reporting, an out-of-order predecessor, overlapping windows, visible Prometheus retries and exhaustion, stable completed reports, and PostgreSQL reads during a Redis outage.

Live verification is open for a staging workload and reachable HTTPS API, authenticated GitHub rollout reporting and replay, staging Prometheus and Tempo preflight, five investigations with real commit comparisons, Grafana trace access and verdict persistence, and the live detection, false-positive, RCA, and completion-delay baseline.

The Docker smoke run uses a fixture for GitHub commit comparisons and a fixture for Ollama responses. It runs the real Java workers, Prometheus, Tempo, PostgreSQL, Kafka, and LangGraph service. For live acceptance, use the calling repository's real rollout job and the intended local Ollama model. After a successful deployment, verify the saved deployment ID on replay, the Kafka receipt, the worker evidence and trace links, and the brief displayed by the console. Check each brief citation against the underlying report.

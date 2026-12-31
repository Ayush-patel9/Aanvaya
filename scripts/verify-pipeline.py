"""Exercise the disposable Compose stack created by pipeline-smoke.sh."""

import hmac
import json
import os
import subprocess
import sys
import time
from base64 import b64encode
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "pilot"))
from evaluate import evaluate
from load import drive


API = f"http://127.0.0.1:{os.environ['RELEASELENS_SMOKE_API_PORT']}"
PROMETHEUS = f"http://127.0.0.1:{os.environ['RELEASELENS_SMOKE_PROMETHEUS_PORT']}"
ADMIN = os.environ["RELEASELENS_SMOKE_ADMIN_TOKEN"]
COMPOSE = [
    "docker", "compose", "--project-name", os.environ["RELEASELENS_SMOKE_PROJECT"],
    "--env-file", os.environ["RELEASELENS_SMOKE_ENV"], "-f", "compose.yaml",
    "-f", "compose.observability.yaml", "-f", "compose.kafka.yaml", "-f", "compose.pipeline.yaml",
    "-f", "compose.ai.yaml", "-f", "compose.edge.yaml", "-f", "pilot/compose.smoke.yaml",
]


def request(url, expected, token=None, body=None, method=None, extra_headers=None):
    headers = {"Accept": "application/json", **(extra_headers or {})}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        headers["Content-Type"] = "application/json"
    payload = body if isinstance(body, bytes) or body is None else json.dumps(body).encode()
    query = Request(url, payload, headers, method=method)
    try:
        response = urlopen(query, timeout=25)
    except HTTPError as error:
        response = error
    with response:
        if response.code not in expected:
            raise AssertionError(f"{query.get_method()} {url} returned {response.code}, expected {expected}")
        payload = response.read()
        return response.code, json.loads(payload) if payload else None


def wait_for(description, check, timeout=90):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        try:
            result = check()
            if result:
                return result
        except (URLError, TimeoutError, subprocess.TimeoutExpired):
            pass
        time.sleep(1)
    raise AssertionError(f"Timed out waiting for {description}")


def ready_report(url):
    status, report = request(url, (200, 202), ADMIN)
    return report if status == 200 else None


def telemetry_subscribed():
    result = subprocess.run(COMPOSE + [
        "exec", "-T", "kafka", "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:29092",
        "--describe", "--group", "releaselens-pipeline-v1", "--members", "--verbose",
    ], capture_output=True, text=True, timeout=30)
    topic = os.environ.get("RELEASELENS_DEPLOYMENTS_TOPIC", "releaselens.deployments.v1")
    return result.returncode == 0 and any(topic + separator in result.stdout for separator in (":", "("))


def verify_brotli(url, token=None):
    headers = {"Authorization": "Bearer " + token} if token else {}
    with urlopen(Request(url, headers={**headers, "Accept-Encoding": "br"}), timeout=10) as compressed:
        assert compressed.headers["Content-Encoding"] == "br", compressed.headers
        assert "accept-encoding" in compressed.headers.get("Vary", "").lower()
        encoded = compressed.read()
    decoded = subprocess.check_output([
        "node", "-e", "process.stdout.write(require('node:zlib').brotliDecompressSync(require('node:fs').readFileSync(0)))",
    ], input=encoded, timeout=10)
    with urlopen(Request(url, headers={**headers, "Accept-Encoding": "identity"}), timeout=10) as original:
        assert original.headers["Content-Encoding"] is None and original.read() == decoded


def verify_page(url, expected_id_key, ids):
    for offset, deployment_id in enumerate(ids):
        query = urlencode({"limit": 1, "offset": offset})
        with urlopen(Request(f"{url}?{query}", headers={"Authorization": f"Bearer {ADMIN}"}), timeout=10) as response:
            assert response.headers["X-Has-More"] == str(offset + 1 < len(ids)).lower()
            assert [row[expected_id_key] for row in json.load(response)] == [deployment_id]


def api_is_scraped():
    query = urlencode({"query": 'up{job="releaselens-api"}'})
    _, response = request(f"{PROMETHEUS}/api/v1/query?{query}", (200,))
    return any(row["value"][1] == "1" for row in response["data"]["result"])


def publish_dependency_trace(project_id, deployed_at, version="v1", error=False):
    trace_id = uuid4().hex
    parent_id = uuid4().hex[:16]
    start = int((deployed_at + timedelta(seconds=5)).timestamp()) * 1_000_000_000

    def batch(service, span):
        attributes = {
            "service.name": service, "service.version": version,
            "releaselens.project.id": project_id, "deployment.environment.name": "production",
        }
        return {
            "resource": {"attributes": [
                {"key": key, "value": {"stringValue": value}} for key, value in attributes.items()
            ]},
            "scopeSpans": [{"spans": [{"traceId": trace_id, **span}]}],
        }

    otlp = f"http://127.0.0.1:{os.environ['OTLP_HTTP_PORT']}/v1/traces"
    _, response = request(otlp, (200,), body={"resourceSpans": [
        batch("checkout", {"spanId": parent_id, "name": "reserve", "kind": 3,
                           "startTimeUnixNano": str(start), "endTimeUnixNano": str(start + 300_000_000),
                           "status": {"code": 2 if error else 1}}),
        batch("inventory", {"spanId": uuid4().hex[:16], "parentSpanId": parent_id, "name": "reserve", "kind": 2,
                            "startTimeUnixNano": str(start + 10_000_000), "endTimeUnixNano": str(start + 200_000_000)}),
    ]})
    assert not int((response or {}).get("partialSuccess", {}).get("rejectedSpans", 0))
    # Wait until the trace is searchable before scheduling the deployment.
    search = urlencode({"q": '{ resource.releaselens.project.id = "' + project_id + '" }',
                        "start": int(deployed_at.timestamp()) - 600, "end": int(time.time())})

    def searchable():
        response = subprocess.run(COMPOSE + ["exec", "-T", "api", "curl", "-fsS", "--max-time", "5",
                                              f"http://tempo:3200/api/search?{search}"],
                                  capture_output=True, text=True, timeout=15)
        if response.returncode:
            return False
        return any(int(row["traceID"], 16) == int(trace_id, 16)
                   for row in (json.loads(response.stdout).get("traces") or []))

    wait_for("OTLP trace to be searchable in Tempo", searchable)
    return trace_id


def publish_histograms(project_id, version, seconds, error_percent):
    otlp = f"http://127.0.0.1:{os.environ['OTLP_HTTP_PORT']}/v1/metrics"
    started_ns = time.time_ns()
    until = time.monotonic() + seconds
    attributes = {
        "service.name": "checkout", "service.version": version, "service.instance.id": version,
        "releaselens.project.id": project_id, "deployment.environment.name": "production",
    }
    for step in range(1, 100):
        points = []
        for status, share in (("200", 100 - error_percent), ("500", error_percent)):
            count = step * share
            points.append({
                "attributes": [{"key": "http.response.status_code", "value": {"stringValue": status}}],
                "startTimeUnixNano": str(started_ns), "timeUnixNano": str(time.time_ns()),
                "count": str(count), "sum": count * 0.2,
                "explicitBounds": [0.1, 0.25, 0.5], "bucketCounts": ["0", str(count), "0", "0"],
            })
        _, response = request(otlp, (200,), body={"resourceMetrics": [{
            "resource": {"attributes": [
                {"key": key, "value": {"stringValue": value}} for key, value in attributes.items()
            ]},
            "scopeMetrics": [{"metrics": [{
                "name": "http.server.request.duration", "unit": "s",
                "histogram": {"aggregationTemporality": 2, "dataPoints": points},
            }]}],
        }]})
        assert not int((response or {}).get("partialSuccess", {}).get("rejectedDataPoints", 0))
        remaining = until - time.monotonic()
        if remaining <= 0:
            break
        time.sleep(min(3, remaining))


def signed_rollout(setup, payload, expected=(204,), signed=True):
    body = json.dumps(payload).encode()
    signature = hmac.digest(setup["secret"].encode(), body, "sha256").hex() if signed else "0" * 64
    request(API + setup["path"], expected, body=body, extra_headers={
        "X-GitHub-Event": "deployment_status", "X-Hub-Signature-256": "sha256=" + signature,
    })


def verify_regression(project_id, project_url, baseline):
    rules_url = project_url + "/regression-rules"
    assert request(rules_url, (200,), ADMIN)[1]["source"] == "WORKER_DEFAULTS"
    rules = {"minimumRequests": 250, "errorRateIncrease": 0.08,
             "latencyRelativeIncrease": 0.25, "latencyAbsoluteIncreaseSeconds": 0.05}
    request(rules_url, (401,), body=rules, method="PUT")
    request(rules_url, (400,), ADMIN, {**rules, "errorRateIncrease": 10}, "PUT")
    assert request(rules_url, (200,), ADMIN, rules, "PUT")[1]["rules"] == rules
    _, setup = request(project_url + "/github-webhook", (200,), ADMIN, {
        "repositoryId": 123456, "serviceKey": "checkout",
    })
    print("Sending baseline and release histograms to the OpenTelemetry Collector.", flush=True)
    publish_histograms(project_id, baseline["version"], seconds=54, error_percent=2)
    deployed_at = datetime.now(timezone.utc)
    version = baseline["commitSha"]
    # Native GitHub reports the SHA as its version. Reuse the commit to keep CI independent of GitHub's REST API.
    payload = {
        "repository": {"id": 123456, "full_name": "releaselens/ci"},
        "deployment": {"id": 109876, "sha": version},
        "deployment_status": {"state": "failure", "environment": "production",
                              "created_at": deployed_at.isoformat()},
    }
    signed_rollout(setup, payload, (403,), signed=False)
    signed_rollout(setup, payload)
    assert len(request(project_url + "/deployments", (200,), ADMIN)[1]) == 1
    payload["deployment_status"]["state"] = "success"
    signed_rollout(setup, payload)
    signed_rollout(setup, payload)
    _, deployments = request(project_url + "/deployments", (200,), ADMIN)
    assert len(deployments) == 2, deployments
    release = deployments[0]
    assert release["provider"] == "github-webhook" and release["version"] == version, release
    verify_page(project_url + "/deployments", "id", [release["id"], baseline["id"]])
    verify_page(project_url + "/investigations", "deploymentId", [release["id"], baseline["id"]])
    report_url = f"{project_url}/deployments/{release['id']}/investigation"

    def kafka_receipt():
        _, state = request(report_url + "/advanced", (200,), ADMIN)
        return state["processing"] if state["processing"]["consumedAt"] else None

    receipt = wait_for("Kafka partition and offset", kafka_receipt, timeout=20)
    assert receipt["kafkaPartition"] >= 0 and receipt["kafkaOffset"] >= 0
    request(rules_url, (204,), ADMIN, method="DELETE")
    publish_histograms(project_id, version, seconds=42, error_percent=20)
    trace_id = publish_dependency_trace(project_id, deployed_at, version, error=True)

    report = wait_for("versioned regression and trace investigation", lambda: ready_report(report_url), timeout=120)
    assert report["baselineDeploymentId"] == baseline["id"], report
    assert report["baseline"]["version"] == baseline["version"] and report["release"]["version"] == version, report
    assert report["status"] == "COMPLETE", report
    assert report["changes"]["relation"] == "identical", report
    before, after = report["telemetry"]["before"], report["telemetry"]["after"]
    assert before["version"] == baseline["version"] and after["version"] == version, report
    assert abs(before["serverErrorRate"] - 0.02) < 0.005, report
    assert abs(after["serverErrorRate"] - 0.20) < 0.005, report
    assert before["p95LatencySeconds"] > 0 and after["p95LatencySeconds"] > 0, report
    assert report["regression"]["rulesSource"] == "PROJECT" and report["regression"]["rules"] == rules, report
    request(report_url + "/github-issue", (503,), ADMIN, method="PUT")
    assert report["regression"]["analysisEngine"] == "PYTHON", report["regression"]
    assert report["rootCauseAnalysis"]["rankingEngine"] == "PYTHON", report["rootCauseAnalysis"]
    signal = report["regression"]["signals"]["serverErrorRate"]
    assert signal["status"] == "REGRESSION_DETECTED" and signal["zScore"] > signal["criticalZ"], report
    assert report["rootCauseAnalysis"]["status"] == "HYPOTHESES_FOUND", report
    candidate = report["rootCauseAnalysis"]["candidates"][0]
    assert candidate["operation"] == "reserve" and candidate["signal"] == "ERROR_SPAN", candidate
    assert candidate["baselineTraceCount"] == 0 and candidate["releaseTraceCount"] == 1, candidate
    assert any(int(value, 16) == int(trace_id, 16) for value in candidate["releaseTraceIds"]), candidate
    print("Signed GitHub delivery produced a statistical regression and a Tempo-backed investigation.", flush=True)
    return report_url


def verify_evaluation(project_url, report_url):
    review_url = report_url + "/evaluation/1"
    verdict = {"verdict": "CONFIRMED", "note": "Reviewed in the smoke check"}
    request(review_url, (401,), body=verdict, method="PUT")
    request(report_url + "/evaluation/2", (404,), ADMIN, verdict, "PUT")
    _, review = request(review_url, (200,), ADMIN, verdict, "PUT")
    assert review["candidateRank"] == 1 and review["verdict"] == "CONFIRMED"
    _, summary = request(project_url + "/evaluation", (200,), ADMIN)
    assert summary["reviewCoverage"] == 1 and summary["topCandidateConfirmationRate"] == 1
    request(review_url, (200,), ADMIN, {"verdict": "REJECTED"}, "PUT")
    _, reviews = request(report_url + "/evaluation", (200,), ADMIN)
    assert len(reviews) == 1 and reviews[0]["verdict"] == "REJECTED"
    _, summary = request(project_url + "/evaluation", (200,), ADMIN)
    assert summary["reviewed"] == 1 and summary["topCandidateConfirmationRate"] == 0


def enroll(slug):
    _, project = request(f"{API}/api/v1/projects", (201,), ADMIN, {
        "slug": slug, "name": slug, "repository": "releaselens/ci",
    })
    project_id = project["project"]["id"]
    project_url = f"{API}/api/v1/projects/{project_id}"
    request(project_url + "/services", (201,), ADMIN, {"key": "checkout"})
    request(project_url + "/environments", (201,), ADMIN, {"key": "staging"})
    return project_id, project_url, project["ingestionToken"]


def rollout(project_id, token, version, commit, deployed_at):
    intake_url = f"{API}/api/v1/ingest/projects/{project_id}/deployments"
    payload = {
        "repository": "releaselens/ci", "serviceKey": "checkout", "environmentKey": "staging",
        "externalDeploymentId": version, "version": version, "commitSha": commit,
        "deployedAt": deployed_at.isoformat(),
    }
    _, deployed = request(intake_url, (201,), token, payload)
    _, retried = request(intake_url, (200,), token, payload)
    assert retried["id"] == deployed["id"]
    return deployed


def investigation_url(project_url, deployment):
    return f"{project_url}/deployments/{deployment['id']}/investigation"


def verify_pilot():
    project_id, project_url, token = enroll("ci-http-pilot")
    port = os.environ.get("SMOKE_WORKLOAD_PORT", "18888")
    workload_url = f"http://127.0.0.1:{port}"
    tempo_url = f"http://127.0.0.1:{os.environ['TEMPO_PORT']}"
    grafana_url = f"http://127.0.0.1:{os.environ['GRAFANA_PORT']}"
    credentials = b64encode(f"admin:{os.environ.get('GRAFANA_ADMIN_PASSWORD', 'admin')}".encode()).decode()
    _, settings = request(API + "/api/v1/console/settings", (200,), ADMIN)
    assert settings["grafanaUrl"].endswith(":" + os.environ["GRAFANA_PORT"])
    cases = [
        ("baseline", "healthy", "INCONCLUSIVE", None),
        ("healthy", "healthy", "NO_REGRESSION_DETECTED", None),
        ("5xx", "errors", "REGRESSION_DETECTED", "serverErrorRate"),
        ("latency", "latency", "REGRESSION_DETECTED", "p95Latency"),
        ("missing", "missing", "INCONCLUSIVE", None),
    ]
    deployments = []
    for number, (scenario, mode, _, _) in enumerate(cases, 1):
        version = f"pilot-{number}"
        environment = {
            **os.environ, "RELEASELENS_PROJECT_ID": project_id, "SERVICE_KEY": "checkout",
            "ENVIRONMENT_KEY": "staging", "RELEASE_VERSION": version, "PILOT_PORT": port,
            "PILOT_MODE": mode, "OTEL_EXPORTER_OTLP_ENDPOINT": f"http://127.0.0.1:{os.environ['OTLP_HTTP_PORT']}",
        }
        with subprocess.Popen([sys.executable, str(ROOT / "pilot/workload.py")], env=environment) as workload:
            try:
                wait_for(version + " workload readiness", lambda: workload.poll() is None
                         and request(workload_url + "/health", (200,))[1]["version"] == version, timeout=15)
                deployments.append(rollout(project_id, token, version, f"{number:040x}", datetime.now(timezone.utc)))
                with ThreadPoolExecutor(max_workers=1) as pool:
                    traffic = pool.submit(drive, workload_url, 66)
                    if mode == "healthy" and number == 1:
                        preflight = [
                            sys.executable, str(ROOT / "pilot/preflight.py"),
                            "--prometheus", PROMETHEUS, "--tempo", tempo_url,
                        ]
                        def preflight_passes():
                            result = subprocess.run(preflight, env=environment, capture_output=True, text=True, timeout=25)
                            if result.returncode == 0:
                                print(result.stdout, end="", flush=True)
                            return result.returncode == 0

                        wait_for("workload telemetry preflight", preflight_passes, timeout=60)
                        wrong = subprocess.run(preflight + ["--version", "wrong-version"], env=environment,
                                               capture_output=True, text=True, timeout=25)
                        assert wrong.returncode == 1 and "expected 'wrong-version', observed 'pilot-1'" in wrong.stdout, wrong
                    totals = traffic.result()
                    assert totals[200] > 100 and (totals[503] > 100 if mode == "errors" else totals[503] == 0), totals
                print(f"HTTP pilot {scenario}: {dict(totals)}", flush=True)
            finally:
                workload.terminate()

    manifest = []
    for index, (scenario, _, expected, signal) in enumerate(cases):
        release = deployments[index]
        report_url = investigation_url(project_url, release)
        report = wait_for(scenario + " investigation", lambda: ready_report(report_url), timeout=120)
        assert report["release"]["id"] == release["id"] and report["release"]["commitSha"] == release["commitSha"], report
        assert report["release"]["version"] == release["version"], report
        assert report["regression"]["status"] == expected, report
        if index == 0:
            assert report["baseline"] is None and report["changes"]["status"] == "NO_BASELINE", report
        else:
            previous = deployments[index - 1]
            assert report["baselineDeploymentId"] == previous["id"], report
            assert report["baseline"]["version"] == previous["version"] and report["baseline"]["commitSha"] == previous["commitSha"], report
            comparison = report["changes"]
            assert comparison["status"] == "COLLECTED" and comparison["relation"] == "ahead", report
            assert comparison["compareUrl"].endswith(f"{previous['commitSha']}...{release['commitSha']}"), report
            assert comparison["files"][0]["path"] == "pilot/workload.py", report
            before, after = report["telemetry"]["before"], report["telemetry"]["after"]
            assert before["requestCount"] > 100 and before["p95LatencySeconds"] > 0, report
            if scenario == "missing":
                assert report["status"] == "PARTIAL" and after["requestCount"] is None, report
            else:
                assert report["status"] == "COMPLETE" and after["requestCount"] > 100, report
                assert after["p95LatencySeconds"] > 0, report
        if signal:
            assert report["regression"]["signals"][signal]["status"] == "REGRESSION_DETECTED", report
            assert abs(after["serverErrorRate"] - (0.25 if scenario == "5xx" else 0)) < 0.03, report
            if scenario == "latency":
                assert after["p95LatencySeconds"] >= 0.5, report
            candidates = report["rootCauseAnalysis"]["candidates"]
            rank = next(i for i, candidate in enumerate(candidates, 1) if candidate["operation"] == "inventory.reserve")
            trace_id = candidates[rank - 1]["releaseTraceIds"][0]
            _, trace = request(f"{grafana_url}/api/datasources/proxy/uid/releaselens-tempo/api/traces/{trace_id}",
                               (200,), extra_headers={"Authorization": "Basic " + credentials})
            assert trace.get("batches") or trace.get("resourceSpans"), trace
            request(f"{report_url}/evaluation/{rank}", (200,), ADMIN, {
                "verdict": "CONFIRMED", "note": "Controlled inventory mode",
            }, "PUT")
            assert any(review["candidateRank"] == rank and review["verdict"] == "CONFIRMED"
                       for review in request(report_url + "/evaluation", (200,), ADMIN)[1])
        manifest.append({"scenario": scenario, "expected": expected,
                         "operation": "inventory.reserve" if signal else None, "report": report})

    assert len(request(project_url + "/deployments", (200,), ADMIN)[1]) == len(cases)
    assert len(request(project_url + "/investigations", (200,), ADMIN)[1]) == len(cases)
    result = evaluate(manifest, 60)
    print("SYNTHETIC STAGING PILOT\n" + json.dumps(result, indent=2), flush=True)
    if output := os.environ.get("SMOKE_PILOT_MANIFEST"):
        Path(output).write_text(json.dumps(manifest, indent=2) + "\n")


def verify_briefs(regression_url, baseline_url):
    _, investigation = request(regression_url, (200,), ADMIN)
    _, advanced = request(regression_url + "/advanced", (200,), ADMIN)
    assert advanced["llmEnabled"] and advanced["brief"] is None, advanced

    request(baseline_url + "/brief", (502,), ADMIN, method="PUT")
    assert request(baseline_url + "/advanced", (200,), ADMIN)[1]["brief"] is None
    _, brief = request(regression_url + "/brief", (200,), ADMIN, method="PUT")
    assert brief["model"] == "smoke-model", brief
    assert "[regression]" in brief["text"] and "[candidate-1]" in brief["text"], brief
    assert request(regression_url + "/advanced", (200,), ADMIN)[1]["brief"] == brief

    subprocess.run(COMPOSE + ["stop", "ollama-fixture"], check=True, timeout=45)
    try:
        assert request(regression_url + "/brief", (200,), ADMIN, method="PUT")[1] == brief
        request(baseline_url + "/brief", (502,), ADMIN, method="PUT")
        assert request(regression_url, (200,), ADMIN)[1] == investigation
    finally:
        subprocess.run(COMPOSE + ["start", "ollama-fixture"], check=True, timeout=45)
    print("LangGraph formatted a saved regression brief, rejected an invented citation, and preserved reports during model outage.", flush=True)


def verify_python_recovery():
    project_id, project_url, token = enroll("ci-python-recovery")
    subprocess.run(COMPOSE + ["stop", "ai"], check=True, timeout=45)
    try:
        release = rollout(project_id, token, "python-recovery", "9" * 40,
                          datetime.now(timezone.utc) - timedelta(minutes=10))
        url = investigation_url(project_url, release)

        def waiting_to_retry():
            code, report = request(url, (200, 202), ADMIN)
            return code == 202 and any(job["kind"] == "regression" and job["status"] == "RETRY_SCHEDULED"
                                       for job in report["evidence"])

        wait_for("Python analysis retry", waiting_to_retry, timeout=45)
    finally:
        subprocess.run(COMPOSE + ["start", "ai"], check=True, timeout=45)

    report = wait_for("Python analysis recovery", lambda: ready_report(url), timeout=90)
    assert report["regression"]["analysisEngine"] == "PYTHON", report
    assert report["regression"]["status"] == "INCONCLUSIVE", report
    print("Python analysis retried an interrupted request and recovered the deployment evidence.", flush=True)


def verify_failure_paths():
    project_id, project_url, token = enroll("ci-failure-paths")
    now = datetime.now(timezone.utc)
    stop = lambda service: subprocess.run(COMPOSE + ["stop", service], check=True, timeout=45)
    start = lambda service: subprocess.run(COMPOSE + ["start", service], check=True, timeout=45)
    stop("investigation-worker")
    stop("knowledge-worker")
    stop("prometheus")
    try:
        rollout(project_id, token, "history-base", "1" * 40, now - timedelta(minutes=30))
        newer = rollout(project_id, token, "history-newer", "3" * 40, now - timedelta(minutes=20))
        url = investigation_url(project_url, newer)

        def telemetry_retry():
            code, current = request(url, (200, 202), ADMIN)
            return code == 202 and any(job["kind"] == "telemetry" and job["status"] == "RETRY_SCHEDULED"
                                       and job["attempts"] >= 1 and "prometheus" in job["reason"]
                                       for job in current["evidence"])

        wait_for("delayed Prometheus retry and diagnostics", telemetry_retry)
        late = rollout(project_id, token, "history-late", "2" * 40, now - timedelta(minutes=21, seconds=30))
        _, history = request(f"{project_url}/deployments/{newer['id']}", (200,), ADMIN)
        assert history["previousDeploymentId"] == late["id"], history
        overlap = rollout(project_id, token, "history-overlap", "4" * 40, now - timedelta(minutes=19, seconds=45))
        overlap_url = investigation_url(project_url, overlap)

        def exhausted():
            code, current = request(overlap_url, (200, 202), ADMIN)
            return code == 202 and any(job["kind"] == "telemetry" and job["status"] == "UNAVAILABLE"
                                       and job["attempts"] == 3 for job in current["evidence"])

        wait_for("Prometheus retry exhaustion", exhausted, timeout=110)
    finally:
        start("prometheus")
        start("investigation-worker")

    report = wait_for("out-of-order report", lambda: ready_report(url))
    assert report["regression"]["status"] == "INCONCLUSIVE" and report["status"] == "PARTIAL", report
    assert report["baseline"]["version"] == "history-base" and "earlier deployment" in report["comparisonAmbiguity"], report
    overlap_report = wait_for("overlap report", lambda: ready_report(overlap_url))
    assert overlap_report["regression"]["status"] == "INCONCLUSIVE" and overlap_report["status"] == "PARTIAL", overlap_report
    assert "inside the observation windows" in overlap_report["comparisonAmbiguity"], overlap_report
    assert overlap_report["telemetry"]["status"] == "UNAVAILABLE", overlap_report

    start("knowledge-worker")
    search = f"{API}/api/v1/knowledge/search?" + urlencode({"projectId": project_id, "q": "checkout", "limit": 20})
    expected = {newer["id"], overlap["id"]}
    wait_for("batched knowledge indexing for deployments with shared entities", lambda:
             expected <= {row["deploymentId"] for row in request(search, (200,), ADMIN)[1]})

    rollout(project_id, token, "history-after-completion", "5" * 40, now - timedelta(minutes=20, seconds=30))
    assert request(url, (200,), ADMIN)[1] == report
    print("Out-of-order and overlapping rollouts stayed inconclusive. Prometheus retries were visible and exhausted. Completed reports remained stable.", flush=True)


def main():
    wait_for("API readiness", lambda: request(API + "/actuator/health/readiness", (200, 503))[0] == 200)
    with urlopen(API + "/", timeout=25) as console:
        assert console.url.endswith("/console/index.html") and b"<title>Aanvaya</title>" in console.read()
    verify_brotli(API + "/console/console.css")
    with urlopen(Request(API + "/console/mark.webp", headers={"Accept-Encoding": "br"}), timeout=10) as mark:
        assert mark.headers["Content-Encoding"] is None
        assert mark.read(12)[8:12] == b"WEBP"
    request(f"{API}/api/v1/projects", (401,))
    _, project = request(f"{API}/api/v1/projects", (201,), ADMIN, {
        "slug": "ci-pipeline", "name": "CI pipeline", "repository": "releaselens/ci",
    })
    project_id = project["project"]["id"]
    project_url = f"{API}/api/v1/projects/{project_id}"
    history_url = project_url + "/deployments"
    request(project_url + "/services", (201,), ADMIN, {"key": "checkout"})
    request(project_url + "/environments", (201,), ADMIN, {"key": "production"})
    assert request(history_url, (200,), ADMIN)[1] == []

    intake = f"{API}/api/v1/ingest/projects/{project_id}/deployments"
    deployed_at = datetime.now(timezone.utc) - timedelta(seconds=15)
    trace_id = publish_dependency_trace(project_id, deployed_at)
    release = {
        "repository": "releaselens/ci", "serviceKey": "checkout", "environmentKey": "production",
        "externalDeploymentId": "ci-deployment", "version": "v1", "commitSha": "a" * 40,
        "deployedAt": deployed_at.isoformat(),
    }
    request(intake, (401,), body=release)
    request(intake, (400,), project["ingestionToken"], {**release, "version": ""})
    assert request(history_url, (200,), ADMIN)[1] == []
    wait_for("telemetry worker subscription before Kafka outage", telemetry_subscribed)
    subprocess.run(COMPOSE + ["stop", "kafka"], check=True, timeout=45)
    try:
        _, deployment = request(intake, (201,), project["ingestionToken"], release)
        _, replay = request(intake, (200,), project["ingestionToken"], release)
        assert deployment["id"] == replay["id"]
        request(intake, (409,), project["ingestionToken"], {**release, "version": "different-release"})
        report_url = investigation_url(project_url, deployment)
        _, queued = request(report_url, (202,), ADMIN)
        assert queued["phase"] == "OUTBOX" and queued["publishedAt"] is None, queued
    finally:
        subprocess.run(COMPOSE + ["start", "kafka"], check=True, timeout=45)
    assert request(history_url, (200,), ADMIN)[1] == [deployment]
    assert request(history_url + "?q=PRODUCTION&serviceKey=checkout", (200,), ADMIN)[1] == [deployment]
    assert request(history_url + "?q=%25", (200,), ADMIN)[1] == []
    list_key = f"aanvaya:deployments:v2:{project_id}:1"
    ttl = subprocess.check_output(COMPOSE + ["exec", "-T", "redis", "redis-cli", "TTL", list_key], text=True, timeout=15)
    assert 0 < int(ttl) <= 60
    deployment_id = deployment["id"]
    request(report_url, (401,), project["ingestionToken"])
    request(f"{API}/api/v1/projects/{uuid4()}/deployments/{deployment_id}/investigation", (404,), ADMIN)

    report = wait_for("Kafka processing and investigation assembly", lambda: ready_report(report_url), timeout=150)
    verify_brotli(report_url, ADMIN)
    assert report["deploymentId"] == deployment_id
    assert report["status"] == "PARTIAL"
    assert report["telemetry"]["status"] == report["changes"]["status"] == "NO_BASELINE"
    assert report["regression"]["status"] == "INCONCLUSIVE"
    assert report["rootCauseAnalysis"]["status"] == "INCONCLUSIVE"
    _, summaries = request(project_url + "/investigations", (200,), ADMIN)
    assert summaries == [{"deploymentId": deployment_id, "status": "PARTIAL",
                          "regressionStatus": "INCONCLUSIVE", "candidateCount": 0,
                          "dependencyStatus": "COLLECTED"}], summaries
    # Chromium may send this IANA alias even on a host whose PostgreSQL timezone data omits it.
    _, activity = request(history_url + "/activity?zone=Asia%2FCalcutta", (200,), ADMIN)
    assert [day["deployments"] for day in activity["days"]] == [1], activity
    assert activity["days"][0]["investigated"] == 1 and activity["days"][0]["services"] == ["checkout"]
    assert activity["regressions"] == []
    graph = report["dependencyGraph"]
    assert graph["status"] == "COLLECTED" and graph["nodes"] == ["checkout", "inventory"], graph
    assert len(graph["edges"]) == 1
    edge = graph["edges"][0]
    assert (edge["source"], edge["target"], edge["observedCalls"]) == ("checkout", "inventory", 1), edge
    assert int(edge["traceIds"][0], 16) == int(trace_id, 16)
    request(report_url + "/evaluation", (200,), ADMIN)
    _, summary = request(project_url + "/evaluation", (200,), ADMIN)
    assert summary["candidates"] == 0 and summary["topCandidateConfirmationRate"] is None
    work = subprocess.check_output(COMPOSE + [
        "exec", "-T", "postgres", "psql", "-XAt", "-U", "releaselens", "-d", "releaselens", "-c",
        "SELECT (SELECT count(*) FROM deployments), (SELECT count(*) FROM pipeline_runs), "
        "(SELECT count(*) FROM pipeline_evidence), (SELECT count(*) FROM investigations);",
    ], text=True, timeout=15)
    assert work.strip() == "1|1|5|1", work
    search_url = f"{API}/api/v1/knowledge/search?{urlencode({'projectId': project_id, 'q': 'checkout v1', 'limit': 5})}"
    graph_url = f"{API}/api/v1/knowledge/graph?{urlencode({'projectId': project_id})}"
    knowledge = wait_for("knowledge graph and searchable investigation", lambda: (
        (lambda s, g: (s, g) if s and len(g["nodes"]) >= 4 else None)(
            request(search_url, (200,), ADMIN)[1], request(graph_url, (200,), ADMIN)[1])))
    assert knowledge[0] and knowledge[0][0]["deploymentId"] == deployment_id
    assert len(knowledge[1]["edges"]) >= 3
    _, limited_graph = request(graph_url + "&limit=1", (200,), ADMIN)
    assert len(limited_graph["nodes"]) == 1 and not limited_graph["edges"], limited_graph
    print("Kafka delivered one deployment through five evidence jobs. Tempo trace dependencies, regression, and the knowledge graph were persisted.", flush=True)

    with ThreadPoolExecutor(max_workers=1) as pool:
        webhook = pool.submit(verify_regression, project_id, project_url, deployment)
        verify_pilot()
        release_report_url = webhook.result()
    verify_briefs(release_report_url, report_url)
    if os.environ.get("SMOKE_BROWSER") == "1":
        subprocess.run(["node", str(ROOT / "tests/console/pipeline-journey.mjs")], check=True, timeout=90,
                       env={**os.environ, "CONSOLE_BASE_URL": API, "CONSOLE_TOKEN": ADMIN,
                            "CONSOLE_PROJECT_ID": project_id,
                            "CONSOLE_DEPLOYMENT_ID": release_report_url.split("/")[-2]})
    verify_evaluation(project_url, release_report_url)
    request(release_report_url + "/evaluation/1", (200,), ADMIN, {"verdict": "CONFIRMED"}, "PUT")
    _, follow_up = request(intake, (201,), project["ingestionToken"], {
        **release, "externalDeploymentId": "after-regression", "version": "v3",
        "deployedAt": datetime.now(timezone.utc).isoformat(),
    })
    advanced_path = f"/deployments/{follow_up['id']}/investigation/advanced"
    _, advanced = request(project_url + advanced_path, (200,), ADMIN)
    assert len(advanced["historicalIncidents"]) == 1, advanced
    assert advanced["historicalIncidents"][0]["operation"] == "reserve", advanced
    request(f"{API}/api/v1/projects/{uuid4()}" + advanced_path, (404,), ADMIN)
    print("Kafka receipts, project rule snapshots, and confirmed incident retrieval passed.", flush=True)
    verify_python_recovery()
    verify_failure_paths()

    _, latest = request(history_url, (200,), ADMIN)
    assert latest[0]["id"] == follow_up["id"], latest
    key = f"releaselens:investigation:v1:{project_id}:{deployment_id}"
    assert request(report_url, (200,), ADMIN)[1] == report
    ttl = subprocess.check_output(COMPOSE + ["exec", "-T", "redis", "redis-cli", "TTL", key], text=True, timeout=15)
    assert 0 < int(ttl) <= 300
    subprocess.run(COMPOSE + ["stop", "redis"], check=True, timeout=30)
    assert request(report_url, (200,), ADMIN)[1] == report
    assert request(history_url, (200,), ADMIN)[1] == latest
    print("Redis cached deployment history and completed reports. PostgreSQL served both during the cache outage.", flush=True)

    wait_for("authenticated API metrics scrape", api_is_scraped, timeout=40)
    print("Prometheus scraped the authenticated API endpoint.", flush=True)


if __name__ == "__main__":
    main()

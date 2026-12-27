"""Exercise the disposable Compose stack created by pipeline-smoke.sh."""

import hmac
import json
import os
import subprocess
import time
from datetime import datetime, timedelta, timezone
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4


API = f"http://127.0.0.1:{os.environ['RELEASELENS_SMOKE_API_PORT']}"
PROMETHEUS = f"http://127.0.0.1:{os.environ['RELEASELENS_SMOKE_PROMETHEUS_PORT']}"
ADMIN = os.environ["RELEASELENS_SMOKE_ADMIN_TOKEN"]
COMPOSE = [
    "docker", "compose", "--project-name", os.environ["RELEASELENS_SMOKE_PROJECT"],
    "--env-file", os.environ["RELEASELENS_SMOKE_ENV"], "-f", "compose.yaml",
    "-f", "compose.observability.yaml", "-f", "compose.kafka.yaml", "-f", "compose.pipeline.yaml",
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
        except (URLError, TimeoutError):
            pass
        time.sleep(1)
    raise AssertionError(f"Timed out waiting for {description}")


def ready_report(url):
    status, report = request(url, (200, 202), ADMIN)
    return report if status == 200 else None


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
    request(report_url + "/brief", (503,), ADMIN, method="PUT")
    request(report_url + "/github-issue", (503,), ADMIN, method="PUT")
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


def main():
    wait_for("API readiness", lambda: request(API + "/actuator/health/readiness", (200, 503))[0] == 200)
    with urlopen(API + "/", timeout=25) as console:
        assert console.url.endswith("/console/index.html") and b"ReleaseLens" in console.read()
    request(f"{API}/api/v1/projects", (401,))
    _, project = request(f"{API}/api/v1/projects", (201,), ADMIN, {
        "slug": "ci-pipeline", "name": "CI pipeline", "repository": "releaselens/ci",
    })
    project_id = project["project"]["id"]
    project_url = f"{API}/api/v1/projects/{project_id}"
    request(project_url + "/services", (201,), ADMIN, {"key": "checkout"})
    request(project_url + "/environments", (201,), ADMIN, {"key": "production"})

    intake = f"{API}/api/v1/ingest/projects/{project_id}/deployments"
    deployed_at = datetime.now(timezone.utc) - timedelta(seconds=15)
    trace_id = publish_dependency_trace(project_id, deployed_at)
    release = {
        "repository": "releaselens/ci", "serviceKey": "checkout", "environmentKey": "production",
        "externalDeploymentId": "ci-deployment", "version": "v1", "commitSha": "a" * 40,
        "deployedAt": deployed_at.isoformat(),
    }
    _, deployment = request(intake, (201,), project["ingestionToken"], release)
    _, replay = request(intake, (200,), project["ingestionToken"], release)
    assert deployment["id"] == replay["id"]
    deployment_id = deployment["id"]
    report_url = f"{project_url}/deployments/{deployment_id}/investigation"
    request(report_url, (401,), project["ingestionToken"])
    request(f"{API}/api/v1/projects/{uuid4()}/deployments/{deployment_id}/investigation", (404,), ADMIN)

    report = wait_for("Kafka processing and investigation assembly", lambda: ready_report(report_url), timeout=150)
    assert report["deploymentId"] == deployment_id
    assert report["status"] == "PARTIAL"
    assert report["telemetry"]["status"] == report["changes"]["status"] == "NO_BASELINE"
    assert report["regression"]["status"] == "INCONCLUSIVE"
    assert report["rootCauseAnalysis"]["status"] == "INCONCLUSIVE"
    _, summaries = request(project_url + "/investigations", (200,), ADMIN)
    assert summaries == [{"deploymentId": deployment_id, "status": "PARTIAL",
                          "regressionStatus": "INCONCLUSIVE", "candidateCount": 0,
                          "dependencyStatus": "COLLECTED"}], summaries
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

    release_report_url = verify_regression(project_id, project_url, deployment)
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

    key = f"releaselens:investigation:v1:{project_id}:{deployment_id}"
    ttl = subprocess.check_output(COMPOSE + ["exec", "-T", "redis", "redis-cli", "TTL", key], text=True, timeout=15)
    assert 0 < int(ttl) <= 300
    subprocess.run(COMPOSE + ["stop", "redis"], check=True, timeout=30)
    assert request(report_url, (200,), ADMIN)[1] == report
    print("Redis cached the completed report and PostgreSQL served it during the cache outage.", flush=True)

    wait_for("authenticated API metrics scrape", api_is_scraped, timeout=40)
    print("Prometheus scraped the authenticated API endpoint.", flush=True)


if __name__ == "__main__":
    main()

"""Exercise the disposable Compose stack created by pipeline-smoke.sh."""

import json
import os
import subprocess
import time
from datetime import datetime, timezone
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


def request(url, expected, token=None, body=None):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        headers["Content-Type"] = "application/json"
    query = Request(url, None if body is None else json.dumps(body).encode(), headers)
    try:
        response = urlopen(query, timeout=8)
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


def main():
    wait_for("API readiness", lambda: request(API + "/actuator/health/readiness", (200, 503))[0] == 200)
    request(f"{API}/api/v1/projects", (401,))
    _, project = request(f"{API}/api/v1/projects", (201,), ADMIN, {
        "slug": "ci-pipeline", "name": "CI pipeline", "repository": "releaselens/ci",
    })
    project_id = project["project"]["id"]
    project_url = f"{API}/api/v1/projects/{project_id}"
    request(project_url + "/services", (201,), ADMIN, {"key": "checkout"})
    request(project_url + "/environments", (201,), ADMIN, {"key": "production"})

    intake = f"{API}/api/v1/ingest/projects/{project_id}/deployments"
    release = {
        "repository": "releaselens/ci", "serviceKey": "checkout", "environmentKey": "production",
        "externalDeploymentId": "ci-deployment", "version": "v1", "commitSha": "a" * 40,
        "deployedAt": datetime.now(timezone.utc).isoformat(),
    }
    _, deployment = request(intake, (201,), project["ingestionToken"], release)
    _, replay = request(intake, (200,), project["ingestionToken"], release)
    assert deployment["id"] == replay["id"]
    deployment_id = deployment["id"]
    report_url = f"{project_url}/deployments/{deployment_id}/investigation"
    request(report_url, (401,), project["ingestionToken"])
    request(f"{API}/api/v1/projects/{uuid4()}/deployments/{deployment_id}/investigation", (404,), ADMIN)

    report = wait_for("Kafka processing and investigation assembly", lambda: ready_report(report_url))
    assert report["deploymentId"] == deployment_id
    assert report["status"] == "PARTIAL"
    assert report["telemetry"]["status"] == report["changes"]["status"] == "NO_BASELINE"
    assert report["regression"]["status"] == "INCONCLUSIVE"
    work = subprocess.check_output(COMPOSE + [
        "exec", "-T", "postgres", "psql", "-XAt", "-U", "releaselens", "-d", "releaselens", "-c",
        "SELECT (SELECT count(*) FROM deployments), (SELECT count(*) FROM pipeline_runs), "
        "(SELECT count(*) FROM pipeline_evidence), (SELECT count(*) FROM investigations);",
    ], text=True, timeout=15)
    assert work.strip() == "1|1|3|1", work
    search_url = f"{API}/api/v1/knowledge/search?{urlencode({'projectId': project_id, 'q': 'checkout v1', 'limit': 5})}"
    graph_url = f"{API}/api/v1/knowledge/graph?{urlencode({'projectId': project_id})}"
    knowledge = wait_for("knowledge graph and searchable investigation", lambda: (
        (lambda s, g: (s, g) if s and len(g["nodes"]) >= 4 else None)(
            request(search_url, (200,), ADMIN)[1], request(graph_url, (200,), ADMIN)[1])))
    assert knowledge[0] and knowledge[0][0]["deploymentId"] == deployment_id
    assert len(knowledge[1]["edges"]) >= 3
    print("Kafka delivered one deployment through three evidence jobs; regression, RAG search, and graph facts were persisted.", flush=True)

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

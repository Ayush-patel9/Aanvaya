"""Verify that the staging application's telemetry matches the ReleaseLens deployment."""

import argparse
import json
import os
import re
import sys
import time
from urllib.parse import urlencode
from urllib.request import Request, urlopen

LABELS = {
    "releaselens_project_id": "releaselens.project.id",
    "service_name": "service.name",
    "deployment_environment_name": "deployment.environment.name",
    "service_version": "service.version",
}


def query(base, path, params, token):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    suffix = "?" + urlencode(params) if params else ""
    with urlopen(Request(base.rstrip("/") + path + suffix, headers=headers), timeout=8) as response:
        return json.load(response)


def mismatches(observed, expected):
    return ", ".join(
        f"{key}: expected {value!r}, observed {observed[key]!r}" if key in observed
        else f"{key}: missing (expected {value!r})"
        for key, value in expected.items() if observed.get(key) != value
    )


def closest(rows, expected):
    unique = {tuple((key, row[key]) for key in expected if key in row) for row in rows}
    ordered = sorted(unique, key=lambda row: (-sum(expected[key] == value for key, value in row), row))
    return [mismatches(dict(row), expected) or "Identity labels match" for row in ordered[:3]]


def prometheus(args, expected):
    token = os.environ.get("PILOT_PROMETHEUS_TOKEN")

    def prom(expression):
        result = query(args.prometheus, "/api/v1/query", {"query": expression}, token)
        if result["status"] != "success":
            raise ValueError("Prometheus rejected the query")
        return result["data"]["result"]

    identity = ",".join(f"{key}={json.dumps(value)}" for key, value in expected.items())
    selector = identity + ',http_response_status_code=~"[1-5][0-9][0-9]"'
    window = f"[{args.window}s]"
    checks = [
        (args.counter, f"sum(increase({args.counter}{{{selector}}}{window})) > 0"),
        (args.bucket, f"histogram_quantile(0.95, sum by (le) (increase({args.bucket}{{{selector}}}{window}))) >= 0"),
    ]
    ok = True
    for metric, expression in checks:
        if prom(expression):
            print(f"PASS {metric}")
            continue
        ok = False
        print(f"FAIL {metric}: no positive counter increase or usable latency quantile for this identity")
        rows = [row["metric"] for row in prom(metric)]
        diagnostics = closest(rows, expected)
        for detail in diagnostics:
            print(f"  {detail}")
        matched = [row for row in rows if not mismatches(row, expected)]
        if not rows:
            print("  No current series for this metric")
        elif matched and not any(re.fullmatch("[1-5][0-9][0-9]", row.get("http_response_status_code", "")) for row in matched):
            print("  http_response_status_code is missing or invalid")
        elif matched:
            print("  Check traffic, scrape timing, and classic histogram buckets")
    return ok


def tempo(args, expected):
    token = os.environ.get("PILOT_TEMPO_TOKEN")
    now = int(time.time())

    def search(traceql):
        return query(args.tempo, "/api/search",
                     {"q": traceql, "start": now - args.window, "end": now + 1, "limit": 12}, token).get("traces") or []

    def resources(traces):
        for row in traces:
            trace = query(args.tempo, "/api/traces/" + row["traceID"], {}, token)
            for batch in trace.get("resourceSpans", trace.get("batches", [])):
                yield row["traceID"], {
                    item["key"]: item["value"]["stringValue"]
                    for item in batch.get("resource", {}).get("attributes", [])
                    if "stringValue" in item["value"]
                }

    exact = " && ".join(f"resource.{key} = {json.dumps(value)}" for key, value in expected.items())
    for trace_id, labels in resources(search("{ " + exact + " }")):
        if not mismatches(labels, expected):
            print(f"PASS Tempo trace {trace_id}")
            return True
    print("FAIL Tempo: no searchable and retrievable trace matches this identity")
    # Nearby traces can still expose a wrong service, version, or other resource tag.
    any_label = " || ".join(f"resource.{key} = {json.dumps(value)}" for key, value in expected.items())
    nearby = search("{ " + any_label + " }") or search("{ span:kind = server }")
    for detail in closest((labels for _, labels in resources(nearby)), expected):
        print(f"  {detail}")
    return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prometheus", default="http://127.0.0.1:9090")
    parser.add_argument("--tempo", default="http://127.0.0.1:3200")
    parser.add_argument("--project", default=os.environ.get("RELEASELENS_PROJECT_ID"))
    parser.add_argument("--service", default=os.environ.get("SERVICE_KEY", "checkout"))
    parser.add_argument("--environment", default=os.environ.get("ENVIRONMENT_KEY", "staging"))
    parser.add_argument("--version", default=os.environ.get("RELEASE_VERSION"))
    parser.add_argument("--window", type=int, default=120)
    parser.add_argument("--counter", default=os.environ.get("RELEASELENS_REQUEST_COUNTER", "http_server_request_duration_seconds_count"))
    parser.add_argument("--bucket", default=os.environ.get("RELEASELENS_LATENCY_BUCKET", "http_server_request_duration_seconds_bucket"))
    args = parser.parse_args()
    if not all((args.project, args.service, args.environment, args.version)) or args.window < 1:
        parser.error("Provide a project, service, environment, version, and positive window")
    for metric in (args.counter, args.bucket):
        if not re.fullmatch(r"[a-zA-Z_:][a-zA-Z0-9_:]*", metric):
            parser.error("Use valid Prometheus metric names")
    expected = dict(zip(LABELS, (args.project, args.service, args.environment, args.version)))
    failures = 0
    for name, check, identity in (
        ("Prometheus", prometheus, expected),
        ("Tempo", tempo, {LABELS[key]: value for key, value in expected.items()}),
    ):
        try:
            failures += not check(args, identity)
        except (OSError, ValueError, KeyError) as failure:
            print(f"FAIL {name}: {failure}", file=sys.stderr)
            failures += 1
    return bool(failures)


if __name__ == "__main__":
    sys.exit(main())

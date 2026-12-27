"""Small checkout/inventory HTTP workload with cumulative OTLP histograms and traces."""

import json
import os
import sys
import threading
import time
from collections import defaultdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4

PROJECT = os.environ["RELEASELENS_PROJECT_ID"]
SERVICE = os.environ.get("SERVICE_KEY", "checkout")
ENVIRONMENT = os.environ.get("ENVIRONMENT_KEY", "staging")
VERSION = os.environ["RELEASE_VERSION"]
MODE = os.environ.get("PILOT_MODE", "healthy")
OTLP = os.environ.get("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:4318").rstrip("/")
BOUNDS = (0.025, 0.05, 0.1, 0.25, 0.5, 0.75, 1.0, 2.0)
STARTED = time.time_ns()
INSTANCE = uuid4().hex
LOCK = threading.Lock()
HISTOGRAMS = defaultdict(lambda: [0, 0.0, [0] * (len(BOUNDS) + 1)])
TRACES = []

if MODE not in ("healthy", "errors", "latency", "missing"):
    sys.exit("PILOT_MODE must be healthy, errors, latency or missing")


def attributes(values):
    return [{"key": key, "value": {"stringValue": value}} for key, value in values.items()]


def resource(service):
    return {"attributes": attributes({
        "releaselens.project.id": PROJECT, "service.name": service,
        "deployment.environment.name": ENVIRONMENT, "service.version": VERSION,
        "service.instance.id": INSTANCE,
    })}


def export(signal, payload):
    headers = {"Content-Type": "application/json"}
    if token := os.environ.get("PILOT_OTLP_TOKEN"):
        headers["Authorization"] = f"Bearer {token}"
    with urlopen(Request(f"{OTLP}/v1/{signal}", json.dumps(payload).encode(), headers), timeout=4) as response:
        result = json.load(response)
        for key, value in result.get("partialSuccess", {}).items():
            if key.startswith("rejected") and int(value):
                raise ValueError(f"Collector rejected {value} {key}")


def publish():
    while True:
        time.sleep(2)
        with LOCK:
            points = [{
                "attributes": attributes({"http.response.status_code": str(status)}),
                "startTimeUnixNano": str(STARTED), "timeUnixNano": str(time.time_ns()),
                "count": str(count), "sum": duration, "explicitBounds": BOUNDS,
                "bucketCounts": list(map(str, buckets)),
            } for status, (count, duration, buckets) in HISTOGRAMS.items()]
            traces = TRACES[:]
            TRACES.clear()
        signals = {}
        if points:
            signals["metrics"] = {"resourceMetrics": [{
                "resource": resource(SERVICE),
                "scopeMetrics": [{"metrics": [{
                    "name": "http.server.request.duration", "unit": "s",
                    "histogram": {"aggregationTemporality": 2, "dataPoints": points},
                }]}],
            }]}
        if traces:
            signals["traces"] = {"resourceSpans": [
                {"resource": resource(service), "scopeSpans": [{"spans": spans}]}
                for service, spans in (
                    (SERVICE, [span for trace in traces for span in trace[:2]]),
                    ("inventory", [trace[2] for trace in traces]),
                )
            ]}
        for signal, payload in signals.items():
            try:
                export(signal, payload)
            except (OSError, ValueError) as failure:
                print(f"OTLP {signal} export failed: {failure}", file=sys.stderr, flush=True)


def span(trace, name, kind, start, end, status, span_id=None, parent=None):
    result = {
        "traceId": trace, "spanId": span_id or uuid4().hex[:16], "name": name, "kind": kind,
        "startTimeUnixNano": str(start), "endTimeUnixNano": str(end),
        "status": {"code": 2 if status >= 500 else 1},
    }
    if parent:
        result["parentSpanId"] = parent
    return result


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send_json(self, status, body):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(body).encode())


class Inventory(Handler):
    def do_GET(self):
        started = time.time_ns()
        time.sleep(0.65 if MODE == "latency" else 0.012)
        status = 503 if MODE == "errors" and self.path == "/reserve/fail" else 200
        self.send_json(status, {"started": started, "ended": time.time_ns()})


class Checkout(Handler):
    def do_GET(self):
        if self.path == "/health":
            self.send_json(200, {"version": VERSION, "mode": MODE})
            return
        if self.path not in ("/checkout", "/checkout/fail"):
            self.send_error(404)
            return
        start = time.time_ns()
        path = "/reserve/fail" if self.path.endswith("/fail") else "/reserve"
        downstream = Request(f"http://127.0.0.1:{inventory.server_port}{path}")
        try:
            response = urlopen(downstream, timeout=3)
        except HTTPError as failure:
            response = failure
        except URLError:
            self.send_json(502, {"error": "inventory unavailable"})
            return
        with response:
            status, timing = response.code, json.load(response)
        end = time.time_ns()
        if MODE != "missing":
            self.record(start, end, status, timing)
        self.send_json(status, {"version": VERSION})

    def record(self, start, end, status, timing):
        duration = (end - start) / 1e9
        trace_id, root_id, client_id = uuid4().hex, uuid4().hex[:16], uuid4().hex[:16]
        with LOCK:
            count, total, buckets = HISTOGRAMS[status]
            bucket = next((i for i, bound in enumerate(BOUNDS) if duration <= bound), len(BOUNDS))
            buckets[bucket] += 1
            HISTOGRAMS[status] = [count + 1, total + duration, buckets]
            if len(TRACES) < 500:
                TRACES.append((
                    span(trace_id, "request.checkout", 2, start, end, status, root_id),
                    span(trace_id, "inventory.reserve", 3, start + 1, end - 1, status, client_id, root_id),
                    span(trace_id, "inventory.reserve", 2, timing["started"], timing["ended"], status, parent=client_id),
                ))


if __name__ == "__main__":
    inventory = ThreadingHTTPServer(("127.0.0.1", 0), Inventory)
    threading.Thread(target=inventory.serve_forever, daemon=True).start()
    threading.Thread(target=publish, daemon=True).start()
    ThreadingHTTPServer(("127.0.0.1", int(os.environ.get("PILOT_PORT", "18888"))), Checkout).serve_forever()

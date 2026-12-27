import json
import unittest
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread

from server import make_server, ollama_generator
from workflow import build_workflow


EVIDENCE = {
    "deploymentId": "deployment-2",
    "telemetry": {"status": "COLLECTED", "after": {"requestCount": 300, "authorization": "excluded"}},
    "regression": {"status": "REGRESSION_DETECTED"},
    "rootCauseAnalysis": {"candidates": [{"operation": "inventory.reserve", "releaseTraceCount": 5}]},
    "historicalIncidents": [{"deploymentId": "deployment-1", "operation": "inventory.reserve"}],
    "adminToken": "excluded",
}


def draft(source="telemetry"):
    return {
        "observations": [{"text": "The release window recorded 300 requests.", "sources": [source]}],
        "hypotheses": [{"text": "Inspect inventory.reserve.", "sources": ["candidate-1"]}],
        "gaps": ["The comparison does not establish causation."],
        "next_step": "Review matching Tempo spans.",
    }


@contextmanager
def running(server):
    with server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_address[1]
        finally:
            server.shutdown()
            thread.join()


def post(port, evidence):
    client = HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        client.request("POST", "/v1/brief", json.dumps(evidence), {"Content-Type": "application/json"})
        result = client.getresponse()
        return result.status, json.loads(result.read())
    finally:
        client.close()


class WorkflowTest(unittest.TestCase):
    def test_ingests_selected_fields_and_formats_cited_brief_through_http(self):
        requests = []

        class Ollama(BaseHTTPRequestHandler):
            def do_POST(self):
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                requests.append((self.path, json.loads(raw)))
                body = json.dumps({"message": {"content": json.dumps(draft())}}).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with running(ThreadingHTTPServer(("127.0.0.1", 0), Ollama)) as ollama_port:
            generate = ollama_generator(f"http://127.0.0.1:{ollama_port}", "test-model")
            with running(make_server(("127.0.0.1", 0), build_workflow(generate), "test-model")) as port:
                status, result = post(port, EVIDENCE)

        self.assertEqual(status, 200)
        self.assertEqual(result["model"], "test-model")
        self.assertIn("Unconfirmed hypotheses", result["text"])
        self.assertIn("[candidate-1]", result["text"])
        self.assertEqual(len(requests), 1)
        path, payload = requests[0]
        self.assertEqual(path, "/api/chat")
        self.assertIn("observations", payload["format"]["properties"])
        normalized = json.loads(payload["messages"][1]["content"])
        self.assertEqual(normalized["telemetry"]["after"], {"requestCount": 300})
        self.assertEqual(normalized["prior-incident-1"]["deploymentId"], "deployment-1")
        self.assertNotIn("adminToken", normalized)

    def test_rejects_unknown_citations_and_malformed_input(self):
        workflow = build_workflow(lambda evidence, schema: json.dumps(draft("invented")))
        with running(make_server(("127.0.0.1", 0), workflow, "test-model")) as port:
            self.assertEqual(post(port, EVIDENCE)[0], 502)
            self.assertEqual(post(port, {"request": "missing deployment"})[0], 400)
            self.assertEqual(post(port, {"deploymentId": "a" * 65_536})[0], 413)


if __name__ == "__main__":
    unittest.main()

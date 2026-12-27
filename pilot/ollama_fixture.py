"""Provide deterministic structured responses to the smoke stack's LangGraph service."""

import json
from http.server import BaseHTTPRequestHandler, HTTPServer


class Ollama(BaseHTTPRequestHandler):
    def do_POST(self):
        if self.path != "/api/chat":
            self.send_error(404)
            return
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        sources = json.loads(request["messages"][1]["content"])
        if request["model"] != "smoke-model" or "observations" not in request["format"]["properties"]:
            self.send_error(400)
            return

        if sources["release"]["version"] == "v1":
            draft = {
                "observations": [{"text": "Reject this citation.", "sources": ["invented-source"]}],
                "hypotheses": [], "gaps": [], "next_step": "Review the underlying report.",
            }
        else:
            if (sources.get("regression", {}).get("status") != "REGRESSION_DETECTED"
                    or not sources.get("telemetry", {}).get("after", {}).get("requestCount")
                    or sources.get("candidate-1", {}).get("operation") != "reserve"):
                self.send_error(422)
                return
            draft = {
                "observations": [{"text": "The rollout triggered a regression decision.", "sources": ["regression"]}],
                "hypotheses": [{"text": "The reserve operation may be involved.", "sources": ["candidate-1"]}],
                "gaps": ["Trace correlation leaves causation open."],
                "next_step": "Review the reserve operation in Tempo.",
            }

        body = json.dumps({"message": {"content": json.dumps(draft)}}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


if __name__ == "__main__":
    HTTPServer(("0.0.0.0", 11434), Ollama).serve_forever()

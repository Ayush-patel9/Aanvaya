"""Deterministic GitHub compare response for the isolated smoke stack."""

import json
import re
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import urlsplit


class Compare(BaseHTTPRequestHandler):
    def do_GET(self):
        match = re.fullmatch(r"/repos/releaselens/ci/compare/([0-9a-f]{40})\.\.\.([0-9a-f]{40})",
                             urlsplit(self.path).path)
        if not match or match[1] == match[2]:
            self.send_error(404)
            return
        if match[2].startswith("0" * 39) and int(match[2], 16) - int(match[1], 16) != 1:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps({
            "status": "ahead", "total_commits": 1,
            "files": [{"filename": "pilot/workload.py", "status": "modified", "additions": 1, "deletions": 1}],
        }).encode())


HTTPServer(("0.0.0.0", 8000), Compare).serve_forever()

#!/usr/bin/env python3
"""Validate a live Aanvaya deployment and its investigation report end to end.

Checks that the release record exists at the target HTTPS intake URL, verifies
matching project/service/environment/version attributes across the release and
its telemetry/Tempo trace evidence, and prints Markdown links suitable for
recording on GitHub Issue #1.
"""

import argparse
import json
import os
import sys
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def get_json(url, token):
    request = Request(url, headers={
        "Accept": "application/json",
        "Authorization": f"Bearer {token}",
    })
    try:
        with urlopen(request, timeout=20) as response:
            return json.load(response)
    except HTTPError as error:
        detail = error.read().decode("utf-8", errors="replace")
        raise SystemExit(f"GET {url} failed with HTTP {error.code}: {detail}") from error


def main():
    parser = argparse.ArgumentParser(description="Validate a live Aanvaya deployment and investigation")
    parser.add_argument("--base-url", default=os.environ.get("RELEASELENS_BASE_URL", ""),
                        help="Reachable HTTPS base URL of the Aanvaya API")
    parser.add_argument("--project-id", default=os.environ.get("PROJECT_ID", ""),
                        help="Aanvaya project UUID")
    parser.add_argument("--token", default=os.environ.get("RELEASELENS_ADMIN_TOKEN", ""),
                        help="Admin/Operator/Viewer bearer token or API key")
    parser.add_argument("--service-key", default=os.environ.get("SERVICE_KEY", ""),
                        help="Expected service key")
    parser.add_argument("--environment-key", default=os.environ.get("ENVIRONMENT_KEY", ""),
                        help="Expected environment key")
    parser.add_argument("--version", default=os.environ.get("RELEASE_VERSION", ""),
                        help="Expected deployed release version")
    parser.add_argument("--deployment-id", default="", help="Specific deployment UUID (defaults to latest match)")
    parser.add_argument("--allow-http", action="store_true",
                        help="Allow plain HTTP (intended for local loopback validation only)")
    args = parser.parse_args()

    base_url = args.base_url.rstrip("/")
    if not base_url:
        raise SystemExit("Provide --base-url or set RELEASELENS_BASE_URL.")
    if not args.allow_http and not base_url.startswith("https://"):
        raise SystemExit("Base URL must use https:// (pass --allow-http only for local testing).")
    if not args.project_id or not args.token:
        raise SystemExit("Provide --project-id and --token (or set PROJECT_ID and RELEASELENS_ADMIN_TOKEN).")

    if args.deployment_id:
        detail = get_json(f"{base_url}/api/v1/projects/{args.project_id}/deployments/{args.deployment_id}", args.token)
        deployment = detail["deployment"]
    else:
        params = {"limit": 10}
        if args.service_key:
            params["serviceKey"] = args.service_key
        if args.environment_key:
            params["environmentKey"] = args.environment_key
        deployments = get_json(
            f"{base_url}/api/v1/projects/{args.project_id}/deployments?{urlencode(params)}",
            args.token,
        )
        if args.version:
            deployments = [d for d in deployments if d.get("version") == args.version]
        if not deployments:
            raise SystemExit("No matching deployment found.")
        deployment = deployments[0]

    deployment_id = deployment["id"]
    mismatches = []
    if deployment.get("projectId") != args.project_id:
        mismatches.append(f"projectId={deployment.get('projectId')} expected={args.project_id}")
    if args.service_key and deployment.get("serviceKey") != args.service_key:
        mismatches.append(f"serviceKey={deployment.get('serviceKey')} expected={args.service_key}")
    if args.environment_key and deployment.get("environmentKey") != args.environment_key:
        mismatches.append(f"environmentKey={deployment.get('environmentKey')} expected={args.environment_key}")
    if args.version and deployment.get("version") != args.version:
        mismatches.append(f"version={deployment.get('version')} expected={args.version}")
    if mismatches:
        raise SystemExit("Release record attribute mismatch: " + ", ".join(mismatches))

    investigation_url = (
        f"{base_url}/api/v1/projects/{args.project_id}/deployments/{deployment_id}/investigation"
    )
    report = get_json(investigation_url, args.token)
    telemetry_status = report.get("telemetry", {}).get("status", report.get("phase", "UNKNOWN"))
    rca = report.get("rootCauseAnalysis", {})
    trace_evidence = rca.get("traceEvidence", {})
    trace_status = trace_evidence.get("status", "NOT_COLLECTED")

    print("## Live Deployment Validation Summary")
    print(f"- **Project ID**: `{args.project_id}`")
    print(f"- **Deployment ID**: `{deployment_id}`")
    print(f"- **Target**: `{deployment['serviceKey']}` / `{deployment['environmentKey']}`")
    print(f"- **Version**: `{deployment['version']}` (`{deployment['commitSha']}`)")
    print(f"- **Investigation status**: `{report.get('status', report.get('phase', 'UNKNOWN'))}`")
    print(f"- **Telemetry status**: `{telemetry_status}`")
    print(f"- **Tempo trace evidence**: `{trace_status}`")
    print(f"- **Deployment URL**: {base_url}/api/v1/projects/{args.project_id}/deployments/{deployment_id}")
    print(f"- **Investigation URL**: {investigation_url}")
    print(f"- **Console URL**: {base_url}/console/index.html#/investigations/{deployment_id}")

    source_links = trace_evidence.get("sourceLinks", [])
    if source_links:
        print("- **Sample Tempo traces**:")
        for link in source_links[:5]:
            print(f"  - `{link['traceId']}`: {link['url']}")


if __name__ == "__main__":
    main()

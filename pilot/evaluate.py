"""Evaluate a JSON manifest of expectations and saved ReleaseLens API reports."""

import argparse
import json
from datetime import datetime, timedelta
from pathlib import Path


def evaluate(cases, window_seconds):
    rows = []
    for case in cases:
        report = case["report"]
        operation = case.get("operation")
        candidates = (report.get("rootCauseAnalysis") or {}).get("candidates", [])
        rank = next((i for i, candidate in enumerate(candidates, 1) if candidate["operation"] == operation), None)
        close = datetime.fromisoformat(report["release"]["deployedAt"]) + timedelta(seconds=window_seconds)
        completed = datetime.fromisoformat(report["completedAt"])
        rows.append({
            "scenario": case["scenario"], "version": report["release"]["version"],
            "commit": report["release"]["commitSha"], "expected": case["expected"],
            "actual": report["regression"]["status"], "reportStatus": report["status"],
            "operation": operation, "rank": rank, "secondsAfterClose": round((completed - close).total_seconds(), 3),
        })

    faulty = [row for row in rows if row["operation"]]
    healthy = [row for row in rows if row["expected"] == "NO_REGRESSION_DETECTED"]
    return {
        "scenarios": rows,
        "decisionsMatchingExpected": [sum(row["expected"] == row["actual"] for row in rows), len(rows)],
        "faultsDetected": [sum(row["actual"] == "REGRESSION_DETECTED" for row in faulty), len(faulty)],
        "healthyFalsePositives": [sum(row["actual"] == "REGRESSION_DETECTED" for row in healthy), len(healthy)],
        "top1": [sum(row["rank"] == 1 for row in faulty), len(faulty)],
        "top3": [sum(row["rank"] is not None and row["rank"] <= 3 for row in faulty), len(faulty)],
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--window-seconds", type=int, required=True)
    args = parser.parse_args()
    print(json.dumps(evaluate(json.loads(args.manifest.read_text()), args.window_seconds), indent=2))

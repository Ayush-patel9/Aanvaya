#!/usr/bin/env bash
set -euo pipefail

# Post-deploy health and p95 latency gate with automatic rollback callback.
# Required env:
#   API_URL (e.g. https://aanvaya.example.com)
#   API_TOKEN (Bearer token or API key with read/operator access)
# Optional env:
#   MAX_P95_MS (default: 500)
#   MAX_ERROR_RATE (default: 0.05)
#   ROLLBACK_COMMAND (shell command executed if the gate fails)
API_URL="${API_URL:?Set API_URL}"
API_TOKEN="${API_TOKEN:?Set API_TOKEN}"
MAX_P95_MS="${MAX_P95_MS:-500}"
MAX_ERROR_RATE="${MAX_ERROR_RATE:-0.05}"
ROLLBACK_COMMAND="${ROLLBACK_COMMAND:-}"

trigger_rollback() {
  local reason="$1"
  echo "{\"event\":\"auto_rollback_triggered\",\"reason\":\"${reason}\"}" >&2
  if [[ -n "$ROLLBACK_COMMAND" ]]; then
    bash -c "$ROLLBACK_COMMAND"
  fi
  exit 1
}

if ! curl --fail --silent --show-error --max-time 10 "${API_URL%/}/actuator/health/readiness" >/dev/null; then
  trigger_rollback "readiness_probe_failed"
fi

status_json="$(curl --fail --silent --show-error --max-time 10 \
  -H "Authorization: Bearer ${API_TOKEN}" \
  "${API_URL%/}/api/v1/system/status")" || trigger_rollback "system_status_unreachable"

gate_result="$(python3 - "$status_json" "$MAX_P95_MS" "$MAX_ERROR_RATE" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
max_p95 = float(sys.argv[2])
max_err = float(sys.argv[3])
latency = data.get("latency", {})
p95 = float(latency.get("p95Ms", 0.0))
err = float(latency.get("errorRate", 0.0))
if p95 > max_p95 or err > max_err:
    print(f"slo_breach p95Ms={p95} maxP95Ms={max_p95} errorRate={err} maxErrorRate={max_err}")
    sys.exit(1)
print(f"ok p95Ms={p95} errorRate={err}")
PY
)" || trigger_rollback "$gate_result"

echo "{\"event\":\"deploy_gate_passed\",\"detail\":\"${gate_result}\"}"

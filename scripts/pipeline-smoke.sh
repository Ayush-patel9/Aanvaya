#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."
smoke_python=${SMOKE_PYTHON:-python3}
"$smoke_python" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 11) else "Use Python 3.11+ or set SMOKE_PYTHON.")'
command -v node >/dev/null || { echo "Node.js is required to verify Brotli responses." >&2; exit 1; }
umask 077
scratch=$(mktemp -d)
config="$scratch/stack.env"

export RELEASELENS_SMOKE_PROJECT="releaselens-smoke-$(openssl rand -hex 4)"
export RELEASELENS_SMOKE_ADMIN_TOKEN="$(openssl rand -hex 32)"
export RELEASELENS_SMOKE_API_PORT="${SMOKE_API_PORT:-18086}"
export RELEASELENS_SMOKE_PROMETHEUS_PORT="${SMOKE_PROMETHEUS_PORT:-19097}"
export RELEASELENS_SMOKE_ENV="$config"

cat > "$config" <<EOF
POSTGRES_DB=releaselens
POSTGRES_USER=releaselens
POSTGRES_PASSWORD=$(openssl rand -hex 32)
POSTGRES_PORT=${SMOKE_POSTGRES_PORT:-55437}
KAFKA_HOST_PORT=${SMOKE_KAFKA_PORT:-19096}
RELEASELENS_PORT=$RELEASELENS_SMOKE_API_PORT
PROMETHEUS_PORT=$RELEASELENS_SMOKE_PROMETHEUS_PORT
OTLP_HTTP_PORT=${SMOKE_OTLP_PORT:-14321}
GRAFANA_PORT=${SMOKE_GRAFANA_PORT:-13000}
TEMPO_PORT=${SMOKE_TEMPO_PORT:-13200}
SPRING_KAFKA_BOOTSTRAP_SERVERS=kafka:29092
RELEASELENS_ADMIN_TOKEN=$RELEASELENS_SMOKE_ADMIN_TOKEN
RELEASELENS_METRICS_TOKEN=$(openssl rand -hex 32)
RELEASELENS_GITHUB_WEBHOOK_KEY=$(openssl rand -hex 32)
RELEASELENS_GITHUB_READ_TOKEN=
RELEASELENS_GITHUB_ISSUES_TOKEN=
RELEASELENS_OLLAMA_URL=http://ollama-fixture:11434
RELEASELENS_OLLAMA_MODEL=smoke-model
RELEASELENS_RCA_MODEL=
RELEASELENS_DEPLOYMENT_CACHE_ENABLED=true
RELEASELENS_PIPELINE_POLL_DELAY=1s
RELEASELENS_OBSERVATION_WINDOW_SECONDS=60
RELEASELENS_API_JAVA_OPTIONS='-XX:ActiveProcessorCount=2 -Xms64m -Xmx384m'
RELEASELENS_WORKER_JAVA_OPTIONS='-XX:ActiveProcessorCount=2 -Xms32m -Xmx192m'
EOF
set -a
source "$config"
set +a

stack() {
    docker compose --project-name "$RELEASELENS_SMOKE_PROJECT" --env-file "$config" \
        -f compose.yaml -f compose.observability.yaml -f compose.kafka.yaml -f compose.pipeline.yaml \
        -f compose.ai.yaml -f compose.edge.yaml -f pilot/compose.smoke.yaml "$@"
}

cleanup() {
    result=$?
    if (( result != 0 )); then
        stack ps -a >&2 || true
        stack logs --no-color --tail=35 >&2 || true
    fi
    stack down --volumes || result=1
    rm -- "$config"
    rmdir -- "$scratch"
    exit "$result"
}
trap cleanup EXIT

stack config --quiet
stack up -d --build
"$smoke_python" scripts/verify-pipeline.py

#!/usr/bin/env bash
# Starts coday-durable against the local AgentOS and Factory stack. Runtime integrations are configured in Admin.
set -euo pipefail
cd "$(dirname "$0")"
export AGENTOS_URL="${AGENTOS_URL:-http://localhost:8124}"
export FACTORY_URL="${FACTORY_URL:-http://localhost:8141}"
export DURABLE_LOCAL_STEERING="${DURABLE_LOCAL_STEERING:-true}"
for url in "$AGENTOS_URL/management/health" "$FACTORY_URL/actuator/health"; do
  curl -fsS -o /dev/null --max-time 3 "$url" || echo "WARNING: $url does not answer." >&2
done
./gradlew --stop >/dev/null 2>&1 || true
exec ./gradlew :durable-service:bootRun

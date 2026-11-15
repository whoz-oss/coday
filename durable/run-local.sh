#!/usr/bin/env bash
# Starts coday-durable against the dev stack (AgentOS 8124, Factory 8141), never the Coday you work with (8224 / 8241).
#
#   DURABLE_JUDGE_API_KEY=... DURABLE_SLACK_BOT_TOKEN=... bash durable/run-local.sh
#
# Every value below is a default: a variable already set in the shell wins. Secrets are never written here.
# The Gradle daemon is stopped first: a daemon started earlier keeps its old environment (e.g. DURABLE_JIRA_MODE ignored).
set -euo pipefail

cd "$(dirname "$0")"

# Stack to talk to.
export AGENTOS_URL="${AGENTOS_URL:-http://localhost:8124}"
export FACTORY_URL="${FACTORY_URL:-http://localhost:8141}"

# Agent of the watches' scheduled prompts: a STORED agent (AgentOS refuses to schedule a filesystem one).
# Default: Durablay-scheduler of the namespace.
export DURABLE_AGENTOS_AGENT_CONFIG_ID="${DURABLE_AGENTOS_AGENT_CONFIG_ID:-efa3f30e-c328-42dc-a924-62f877579d4e}"

# Jira through the Atlassian MCP server (AgentOS integration ATLASSIAN). The cloud id, not the site URL.
export DURABLE_JIRA_MODE="${DURABLE_JIRA_MODE:-mcp}"
export DURABLE_JIRA_CLOUD_ID="${DURABLE_JIRA_CLOUD_ID:-4db2a805-5989-4ed0-b28a-63bf46338082}"

# Datadog site only. The MCP server URL belongs to the AgentOS DATADOG integration.
export DURABLE_DATADOG_SITE="${DURABLE_DATADOG_SITE:-datadoghq.eu}"

# LOCAL STEERING (explicit, local dev only): the steering routes of the general Coday agent need no bearer token, only loopback
# callers are accepted and the owner is the OS user running this script (DURABLE_LOCAL_OWNER to change it). Same trust model as
# AgentOS and Factory in their `local` security mode. Set DURABLE_LOCAL_STEERING=false to get the credential mode back
# (DURABLE_AGENT_CREDENTIALS + DURABLE_AGENT_NAMESPACES, see README). The service refuses to start if the bind host is not
# loopback, or if DURABLE_AGENT_CREDENTIALS is also set.
export DURABLE_LOCAL_STEERING="${DURABLE_LOCAL_STEERING:-true}"
export DURABLE_BIND_HOST="${DURABLE_BIND_HOST:-127.0.0.1}"

# Judge (log watches only, Jira watches never call it).
export DURABLE_JUDGE_PROVIDER="${DURABLE_JUDGE_PROVIDER:-jev}"
export DURABLE_JUDGE_BASE_URL="${DURABLE_JUDGE_BASE_URL:-https://router.requesty.ai/v1/chat/completions}"
export DURABLE_JUDGE_MODEL="${DURABLE_JUDGE_MODEL:-typesafe/jev-1.14.0}"
export DURABLE_JUDGE_API_KEY="${DURABLE_JUDGE_API_KEY:-}"
export DURABLE_SLACK_BOT_TOKEN="${DURABLE_SLACK_BOT_TOKEN:-}"

[[ -z "$DURABLE_JUDGE_API_KEY" ]] && echo "note: DURABLE_JUDGE_API_KEY is empty, log watches get no criticality analysis." >&2

for url in "$AGENTOS_URL/management/health" "$FACTORY_URL/actuator/health"; do
  if ! curl -fsS -o /dev/null --max-time 3 "$url"; then
    echo "WARNING: $url does not answer: start AgentOS 8124 / Factory 8141 first." >&2
  fi
done

echo "coday-durable -> AgentOS $AGENTOS_URL, Factory $FACTORY_URL, Jira $DURABLE_JIRA_MODE, agent $DURABLE_AGENTOS_AGENT_CONFIG_ID"
if [[ "$DURABLE_LOCAL_STEERING" == "true" ]]; then
  echo "LOCAL STEERING ON: /api/durable/steering/** answers loopback callers without a token (single user, no multi-user guarantee)." >&2
fi
./gradlew --stop >/dev/null 2>&1 || true
exec ./gradlew :durable-service:bootRun

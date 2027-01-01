#!/usr/bin/env bash
#
# Builds the AgentOS service image and checks what a deployment relies on:
#   - the container becomes healthy (the HEALTHCHECK of the image, on /management/health);
#   - the service runs as the fixed non-root user 10001:10001;
#   - the default plugin JARs are in /app/plugins;
#   - a container without a gateway token refuses to start (it cannot fall back to `local` mode).
#
# Usage (from anywhere):   agentos/scripts/verify-container.sh
# Environment:
#   IMAGE            image tag to build and test            (default: agentos-service:verify)
#   SKIP_BUILD=1     test the existing IMAGE without building it
#   HEALTH_TIMEOUT   seconds to wait for the healthy state  (default: 240)
#
# Needs a running Docker daemon. It uses a throwaway token and encryption disabled: no real secret is involved, and
# the containers it starts are removed when it ends.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
AGENTOS_DIR="$(dirname "$SCRIPT_DIR")"
IMAGE="${IMAGE:-agentos-service:verify}"
HEALTH_TIMEOUT="${HEALTH_TIMEOUT:-240}"
RUN_NAME="agentos-verify-$$"
NO_TOKEN_NAME="agentos-verify-notoken-$$"

fail() {
    echo "FAIL: $*" >&2
    exit 1
}

pass() {
    echo "ok:   $*"
}

cleanup() {
    docker rm --force "$RUN_NAME" "$NO_TOKEN_NAME" > /dev/null 2>&1 || true
}
trap cleanup EXIT

command -v docker > /dev/null || fail "docker is not installed"
docker info > /dev/null 2>&1 || fail "the Docker daemon is not reachable"

if [ "${SKIP_BUILD:-0}" != "1" ]; then
    echo "Building $IMAGE from $AGENTOS_DIR ..."
    docker build --file "$AGENTOS_DIR/agentos-service/Dockerfile" --tag "$IMAGE" "$AGENTOS_DIR"
fi

# 1. The image carries the port and the health check the documentation states.
exposed="$(docker image inspect --format '{{json .Config.ExposedPorts}}' "$IMAGE")"
case "$exposed" in
    *'"8124/tcp"'*) pass "the image exposes 8124" ;;
    *) fail "the image does not expose 8124 (exposed: $exposed)" ;;
esac

healthcheck="$(docker image inspect --format '{{json .Config.Healthcheck.Test}}' "$IMAGE")"
case "$healthcheck" in
    *'localhost:8124/management/health'*) pass "the health check targets localhost:8124/management/health" ;;
    *) fail "unexpected health check: $healthcheck" ;;
esac

# 2. Without a gateway token the container must stop: auth mode needs it, and local mode is refused on 0.0.0.0.
docker run --detach --name "$NO_TOKEN_NAME" \
    --env AGENTOS_ENCRYPTION_KEY=NONE --env AGENTOS_ENCRYPTION_SALT=NONE \
    "$IMAGE" > /dev/null
for _ in $(seq 1 60); do
    state="$(docker inspect --format '{{.State.Status}}' "$NO_TOKEN_NAME")"
    [ "$state" = "running" ] || break
    sleep 2
done
state="$(docker inspect --format '{{.State.Status}}' "$NO_TOKEN_NAME")"
[ "$state" = "exited" ] || fail "the container without a gateway token is still '$state': it must refuse to start"
# Output is captured before it is searched: grep -q closing a pipe early would make `docker logs` fail under pipefail.
no_token_log="$(docker logs "$NO_TOKEN_NAME" 2>&1 || true)"
case "$no_token_log" in
    *AGENTOS_SECURITY_GATEWAY_TOKEN*) pass "a container without a gateway token refuses to start" ;;
    *) fail "the refusal does not name AGENTOS_SECURITY_GATEWAY_TOKEN in the log" ;;
esac

# 3. With a throwaway token (48 hex characters, never a real one) it starts and becomes healthy.
token="verify-$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')"
[ "${#token}" -ge 32 ] || fail "could not generate a 32-character throwaway token"
docker run --detach --name "$RUN_NAME" \
    --env AGENTOS_SECURITY_GATEWAY_TOKEN="$token" \
    --env AGENTOS_ENCRYPTION_KEY=NONE --env AGENTOS_ENCRYPTION_SALT=NONE \
    "$IMAGE" > /dev/null

echo "Waiting up to ${HEALTH_TIMEOUT}s for the container to become healthy ..."
deadline=$((SECONDS + HEALTH_TIMEOUT))
health="starting"
while [ "$SECONDS" -lt "$deadline" ]; do
    state="$(docker inspect --format '{{.State.Status}}' "$RUN_NAME")"
    [ "$state" = "running" ] || {
        docker logs --tail 80 "$RUN_NAME" >&2 || true
        fail "the container stopped ($state) before becoming healthy"
    }
    health="$(docker inspect --format '{{.State.Health.Status}}' "$RUN_NAME")"
    [ "$health" = "healthy" ] && break
    sleep 3
done
if [ "$health" != "healthy" ]; then
    docker logs --tail 80 "$RUN_NAME" >&2 || true
    fail "the container is '$health' after ${HEALTH_TIMEOUT}s"
fi
pass "the container is healthy"

# 4. The probe endpoint answers UP, from inside the container.
body="$(docker exec "$RUN_NAME" curl --fail --silent --max-time 4 http://localhost:8124/management/health)"
case "$body" in
    *'"status":"UP"'*) pass "/management/health reports UP" ;;
    *) fail "/management/health did not report UP: $body" ;;
esac

# 5. Not root, with the fixed ids.
uid="$(docker exec "$RUN_NAME" id -u)"
gid="$(docker exec "$RUN_NAME" id -g)"
[ "$uid" = "10001" ] || fail "the container runs as uid $uid, expected 10001"
[ "$gid" = "10001" ] || fail "the container runs as gid $gid, expected 10001"
pass "the container runs as 10001:10001"

# 6. The default plugins are in the image.
plugins="$(docker exec "$RUN_NAME" sh -c 'ls /app/plugins/*.jar 2> /dev/null | wc -l')"
[ "$plugins" -ge 1 ] || fail "no plugin JAR in /app/plugins"
pass "$plugins plugin JAR(s) in /app/plugins"

# 7. The token never shows up in the logs.
run_log="$(docker logs "$RUN_NAME" 2>&1 || true)"
case "$run_log" in
    *"$token"*) fail "the gateway token appears in the container log" ;;
    *) pass "the gateway token is not in the log" ;;
esac

echo "All container checks passed for $IMAGE"

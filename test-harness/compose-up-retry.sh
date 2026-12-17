#!/usr/bin/env bash
# Bring up the named docker-compose harness services, retrying transient
# failures. `docker compose up --wait <svc>` builds/pulls images on the way up,
# and the base-image pulls (e.g. eclipse-temurin:21-jre-noble for quic-echo) hit
# Docker Hub — which intermittently times out on CI runners
# ("dial tcp ...:443: i/o timeout" / "DeadlineExceeded"), reddening the
# build-linux and android-emulator lanes for no real reason.
#
# Re-running `up` is idempotent: already-running services are reconciled and
# only the failed build/pull is re-attempted, so a retry recovers cleanly.
#
# An attempt that neither succeeds nor fails (a pull stalled on a dead connection) is ended after
# COMPOSE_UP_TIMEOUT seconds (default 600, GNU timeout) and counts as a failed attempt, so the caller gets its answer
# while the job has time left to run what does not need Docker. Overrides for tests: COMPOSE_UP_ATTEMPTS,
# COMPOSE_UP_BACKOFF (seconds per attempt number, default 15).
#
# Usage: test-harness/compose-up-retry.sh <service> [<service> ...]
set -uo pipefail

cd "$(dirname "$0")"

attempts=${COMPOSE_UP_ATTEMPTS:-3}
limit=${COMPOSE_UP_TIMEOUT:-600}
step=${COMPOSE_UP_BACKOFF:-15}
bounded=()
if timeout --version > /dev/null 2>&1; then bounded=(timeout -k 10 "$limit"); fi
for i in $(seq 1 "$attempts"); do
    if "${bounded[@]+"${bounded[@]}"}" docker compose up -d --wait "$@"; then
        exit 0
    fi
    if [ "$i" -lt "$attempts" ]; then
        backoff=$((i * step))
        echo "::warning::'docker compose up --wait $*' failed (attempt $i/$attempts) — likely a transient Docker Hub pull; retrying in ${backoff}s"
        sleep "$backoff"
    fi
done

echo "::error::docker harness failed to come up after $attempts attempts ($*)"
exit 1

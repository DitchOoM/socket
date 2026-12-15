#!/usr/bin/env bash
# Runs INSIDE the runner container (interop-run.sh starts it): the body of quic-interop-gate.yaml's "Run" step for each
# requested cell, one after the other (the runner's docker networks are fixed, so cells cannot overlap on one docker host).
# Keep it in step with that step.
#
#   env: CELLS="our-client:quic-go our-server:ngtcp2 ..."  TESTS="" or a comma list  IMAGE=<our endpoint image>
#        WORK=<shared dir>  REPO=<checkout of the commit under test>  RESULTS=<dir>
#   A parallel run (interop-run.sh with GATE_INTEROP_PARALLEL above 1) hands each container one job, a part of one cell's tests,
#   as CI's shards are: JOB_TESTS (comma list; replaces the cell's test list), JOB_EXTRAS=1|0 (whether this job also runs the
#   cell's extra runs: raised streams, migrating client), JOB_TAG (names the kept logs, so two jobs of a cell do not meet).
#   A cell may also name one extra run alone, our-client-migrating:<peer> or our-server-raised-streams:<peer>: the same run CI's
#   extras step does, without the cell's other tests (a way to check one of them quickly).
#   TESTS stays what the lane was given: only an empty TESTS lets a job retry its expected-to-pass failures, as an unsharded cell does.
set -uo pipefail
cd "$WORK" || exit 1
rm -rf runner && cp -R /opt/runner runner
pins="$REPO/test-harness/quic-interop/peer-images.json"
python3 "$REPO/.github/scripts/quic-interop-pins.py" apply "$pins" "$WORK/runner"
cd runner || exit 1
# GATE_INTEROP_CPUS (a shared host): sim, server and client get a third of that many cpus each (compose `cpus:`); the runner container itself is capped by interop-run.sh.
if [ -n "${GATE_INTEROP_CPUS:-}" ]; then
  per=$(python3 -I -c 'import sys;print(max(0.5, float(sys.argv[1]) / 3))' "$GATE_INTEROP_CPUS")
  sed -i -E "s/^(    container_name: (sim|server|client))\$/\\1\\n    cpus: $per/" docker-compose.yml
fi
# A docker host whose default is 1024 open files per container (docker 25+ on a stock systemd host) cannot run `multiplexing` against
# ngtcp2's server: it answers the first 1015 of the 1999 requests and every later one with its 404 page (137 bytes), the request
# arriving intact, which the runner reports as "File size doesn't match. Original: 32 bytes, downloaded: 137 bytes". The cells run with
# a high limit, as CI's hosts evidently do.
grep -q '^      memlock: 67108864$' docker-compose.yml || { echo "the runner's compose file has no ulimits to extend: the open-file limit cannot be raised"; exit 1; }
sed -i -E 's/^      memlock: 67108864$/&\n      nofile:\n        soft: '"${GATE_INTEROP_NOFILE:-1048576}"'\n        hard: '"${GATE_INTEROP_NOFILE:-1048576}"'/' docker-compose.yml
# Docker 29 adds a raw-PREROUTING drop per container for traffic that enters a bridge other than the container's own: with
# br_netfilter on, the client's datagrams to the server (destination on rightnet) are dropped at br-leftnet before the simulator
# sees them, so every cell reads "not connected" (the TCP wait-for-it, addressed to the simulator itself, still passes).
# nat-unprotected on both networks turns that rule off; docker 28 (CI's) accepts the option and behaves as before.
grep -q 'com.docker.network.bridge.enable_ip_masquerade' docker-compose.yml || { echo "the runner's compose file has no bridge options to extend"; exit 1; }
sed -i -E "s/^(      com.docker.network.bridge.enable_ip_masquerade: 'false')\$/\\1\\n      com.docker.network.bridge.gateway_mode_ipv4: nat-unprotected\\n      com.docker.network.bridge.gateway_mode_ipv6: nat-unprotected/" docker-compose.yml
# The rig check: the open-file limit a cell's container really gets, read from a throwaway container started with the limit the compose
# file now carries. `multiplexing` serves and downloads 1999 files at once-ish (ngtcp2's server holds one fd per served file), plus about
# ten fds of its own: below NEED a cell fails for the rig's sake, so the lane stops here as a rig fault, never as a peer's or our bug.
NEED=4096
want=$(sed -n 's/^        soft: \([0-9]*\)$/\1/p' docker-compose.yml | head -1)
seen=$(docker run --rm --ulimit "nofile=${want:-0}:${want:-0}" --entrypoint sh "$IMAGE" -c 'ulimit -n' 2>/dev/null || echo 0)
echo "rig: cell containers get $seen open files (compose asks for ${want:-none}; multiplexing needs at least $NEED)"
echo "cell containers open files: $seen" > "$RESULTS/rig.txt"
if ! [ "$seen" -ge "$NEED" ] 2>/dev/null; then
  echo "RIG FAULT: cell containers allow $seen open files; multiplexing needs at least $NEED (1999 files held open by the server, plus its own descriptors). This is the docker host's limit, not a peer or our endpoint."
  echo "RIG FAULT: cell containers allow $seen open files, multiplexing needs at least $NEED" > "$RESULTS/rig-fault.txt"
  exit 5
fi
FILE=implementations_quic.json
[ -f "$FILE" ] || FILE=implementations.json
jq --arg img "$IMAGE" '. + {"ditchoom": {"image": $img, "url": "https://github.com/DitchOoM/socket", "role": "both"}}' "$FILE" > /tmp/impl.json && mv /tmp/impl.json "$FILE"

RUNNER_BOUND=30m
mkdir -p "$RESULTS"
exp="$REPO/test-harness/quic-interop/expectations.json"
[ -f "$exp" ] || echo '{}' > "$exp"
gate="$REPO/.github/scripts/quic-interop-gate.py"
evidence="$REPO/.github/scripts/quic-interop-evidence.py"
default_tests=$(jq -r .tests "$REPO/test-harness/quic-interop/peers.json")
rc_all=0

run_pair() { # <tests> <logs> <json> [runner role flags...]
  local t=$1 logs=$2 json=$3 log="${3%.json}.runner.log" rc attempt
  shift 3
  for attempt in 1 2; do
    rc=0
    PYTHONUNBUFFERED=1 timeout --kill-after=2m "$RUNNER_BOUND" python3 run.py "$@" -t "$t" -l "$logs" -j "$json" -d 2>&1 | tee "$log" || rc=$?
    [ "$rc" = 124 ] || [ "$rc" = 137 ] || break
    echo "the runner passed its $RUNNER_BOUND bound (attempt $attempt)"
    docker ps -aq --filter "label=com.docker.compose.project" | xargs -r timeout 60 docker rm -f >/dev/null 2>&1 || true
    rm -rf "$logs" "$json"
  done
  if [ ! -s "$json" ]; then
    echo "the interop runner wrote no results for $(basename "$json") (exit $rc)"
    not_run+=("$(basename "$json")")
  elif ! why=$(python3 "$gate" ran "$json"); then
    echo "interop cell did not run: $(basename "$json"): $why"
    not_run+=("$(basename "$json")")
  fi
}

for cell in $CELLS; do
  DIRECTION=${cell%%:*}; PEER=${cell#*:}
  echo "##### cell $DIRECTION · $PEER"
  I="$WORK/interop/${DIRECTION}__${PEER}"
  ONLY=""
  case "$DIRECTION" in
    our-client-migrating) DIRECTION=our-client; ONLY=migrating ;;
    our-server-raised-streams) DIRECTION=our-server; ONLY=raised ;;
  esac
  rm -rf "$I"; mkdir -p "$I"
  not_run=()
  impl=implementations_quic.json
  [ -f "$impl" ] || impl=implementations.json
  peer_image=$(jq -er --arg p "$PEER" '.[$p].image' "$impl") || { echo "no such peer $PEER"; rc_all=1; continue; }
  pull_failed=0
  for img in "$peer_image" $(grep -oE '^\s*image: *[^$[:space:]]+' docker-compose.yml | awk '{print $2}' | sort -u); do
    for attempt in 1 2 3 4; do
      docker pull --quiet "$img" >/dev/null && break
      [ "$attempt" = 4 ] && { echo "peer image did not pull: $img"; pull_failed=1; }
      sleep $((attempt * 10))
    done
  done
  [ "$pull_failed" = 0 ] || { rc_all=1; continue; }
  case "$DIRECTION" in
    our-client) roles=(-c ditchoom -s "$PEER") ;;
    our-server) roles=(-s ditchoom -c "$PEER") ;;
  esac
  tests=${JOB_TESTS:-${TESTS:-$default_tests}}
  if [ -z "$ONLY" ]; then
    run_pair "$tests" "$I/logs" "$RESULTS/${DIRECTION}__${PEER}.json" "${roles[@]}"
    if [ -z "$TESTS" ] && [ -s "$RESULTS/${DIRECTION}__${PEER}.json" ]; then
      again=$(python3 "$gate" retry "$exp" "$DIRECTION" "$PEER" "$RESULTS/${DIRECTION}__${PEER}.json")
      if [ -n "$again" ]; then
        echo "retrying: $again"
        run_pair "$again" "$I/logs-retry" "$RESULTS/${DIRECTION}__${PEER}.retry" "${roles[@]}"
      fi
    fi
    python3 -I "$evidence" "$I/logs" "$DIRECTION" "$PEER" "$RESULTS/${DIRECTION}__${PEER}.evidence.json" "$I/logs-retry"
  fi
  # An extra run alone (ONLY) is requested outright; beside a whole cell it runs only as CI's extras step does.
  extras=0
  { [ -z "$ONLY" ] && [ -z "$TESTS" ] && [ "${JOB_EXTRAS:-1}" = 1 ]; } && extras=1
  if [ "$DIRECTION" = our-server ] && { [ "$ONLY" = raised ] || [ "$extras" = 1 ]; }; then
    export SERVER_PARAMS=streams=raised
    raised="our-server-raised-streams"
    run_pair multiplexing "$I/logs-raised-streams" "$RESULTS/${raised}__${PEER}.json" "${roles[@]}"
    if [ -s "$RESULTS/${raised}__${PEER}.json" ]; then
      again=$(python3 "$gate" retry "$exp" "$raised" "$PEER" "$RESULTS/${raised}__${PEER}.json")
      [ -z "$again" ] || run_pair "$again" "$I/logs-raised-streams-retry" "$RESULTS/${raised}__${PEER}.retry" "${roles[@]}"
    fi
    unset SERVER_PARAMS
    python3 -I "$evidence" "$I/logs-raised-streams" "$raised" "$PEER" "$RESULTS/${raised}__${PEER}.evidence.json" "$I/logs-raised-streams-retry"
  fi
  if [ "$DIRECTION" = our-client ] && { [ "$ONLY" = migrating ] || [ "$extras" = 1 ]; }; then
    export CLIENT_PARAMS=migrate=active
    run_pair transfer "$I/logs-migrating" "$RESULTS/our-client-migrating__${PEER}.json" "${roles[@]}"
    unset CLIENT_PARAMS
    python3 -I "$evidence" "$I/logs-migrating" our-client-migrating "$PEER" "$RESULTS/our-client-migrating__${PEER}.evidence.json"
    # The judge reads the client's migration summary from this file; CI's step writes it with the same script.
    bash "$REPO/.github/scripts/quic-interop-migration-summary.sh" "$I/logs-migrating" "$RESULTS/our-client-migrating__${PEER}.summary"
  fi
  # GATE_INTEROP_KEEP_LOGS=1: the cell's whole log directory (and the retry's) is kept beside the results.
  [ "${GATE_INTEROP_KEEP_LOGS:-0}" != 1 ] || cp -R "$I" "$RESULTS/logs__${DIRECTION}__${PEER}${JOB_TAG:+__$JOB_TAG}"
  # Whatever the KEEP_LOGS setting: each test that failed or whose result differs from the expectation keeps its log directory
  # (capped and compressed, a cut said loudly), in $RESULTS/failed-logs. A test that passed as expected keeps nothing.
  python3 -I "$REPO/.github/scripts/quic-interop-keep-logs.py" "$exp" "$RESULTS" "$I" "$RESULTS/failed-logs" "--direction=$DIRECTION" "--peer=$PEER" \
    || echo "KEEP-LOGS FAILED: the failed tests' logs of $DIRECTION · $PEER were not kept"
  [ "${#not_run[@]}" -eq 0 ] || { echo "no test ran in: ${not_run[*]}"; rc_all=1; }
done
exit $rc_all

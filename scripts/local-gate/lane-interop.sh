#!/usr/bin/env bash
# Lane "interop": quic-interop-gate.yaml, on the Linux docker host (GATE_LINUX_DOCKER_HOST). Our endpoint image is built from the
# commit (the jar from :quic-quiche:quicInteropJar, docker build of test-harness/quic-interop) on GATE_INTEROP_BUILD_HOST (default:
# the docker host itself; a small shared box that cannot run gradle sets another host and the image is streamed over), the quic-interop-runner
# at the commit peer-images.json pins and every peer image at its pinned digest run in docker, and the results are judged
# on this machine by CI's own .github/scripts/quic-interop-gate.py against test-harness/quic-interop/expectations.json.
#   quick     peers quic-go and ngtcp2, both directions, tests handshake,transfer,retry,multiplexing; the verdict judges
#             only those cells (a filtered copy of the expectations), --stale=fail
#   standard  peers quic-go, ngtcp2, quiche and picoquic, every test and CI's extra cells (retry, raised streams, migration);
#             judged on those peers' cells
#   full      every peer in peers.json; the whole judge, exactly CI's: --stale=fail
# Not mirrored: the peer `chrome` (a headless-Chrome client image) and the held haproxy image (ghcr.io/ditchoom/haproxy-qns,
# pulled with CI's GITHUB_TOKEN). Both are left out of a full run, so a full run's judge reports their cells missing.
# Shared hosts (all optional, from .local-gate.env): GATE_INTEROP_CPUS caps the runner and the cells' containers to that many cpus
# in all; GATE_INTEROP_CLEAN_IMAGES=1 removes every image the run added; GATE_INTEROP_MIN_FREE_GB (default 10) refuses to start
# when the host has less free; everything remote runs under `nice -n 10`. Nothing the lane did not create is touched.
# GATE_INTEROP_PEERS, GATE_INTEROP_TESTS and GATE_INTEROP_CELLS (comma lists; a cell is our-client:<peer> or our-server:<peer>) narrow a run; GATE_INTEROP_KEEP_LOGS=1 brings each
# cell's runner logs (both endpoints' output, qlogs, key logs, pcaps) home in results/logs__<direction>__<peer>. Without it, every test that
# failed or whose result differs from expectations.json still brings its own log directory home, compressed and capped, in
# results/failed-logs/<direction>__<peer>/<test>.tar.gz (quic-interop-keep-logs.py); a test that passed as expected keeps nothing.
# GATE_GRADLE_EXTRA is added to the endpoint jar build's gradle command line (-PbufferVersion=<version> for a buffer that is only in the build host's ~/.m2).
# CI runs each cell on its own VM at once; the runner's docker networks are fixed, so by default the cells run one after another
# (a full run is hours; quick and standard are the loop). GATE_INTEROP_PARALLEL=N (N > 1) runs N jobs at once, each on a docker
# daemon of its own (a docker-in-docker slot), so nothing is shared between two cells; the tests that depend on timing (goodput,
# longrtt, blackhole, loss, corruption, rebind: GATE_INTEROP_SERIAL_TESTS, `-` for none) run afterwards, one job at a time, on
# every cpu. GATE_INTEROP_SLOT_CPUS is the cpus of each parallel slot. See remote/interop-run.sh.
set -uo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
gate_load_config
host=${GATE_LINUX_DOCKER_HOST:?GATE_LINUX_DOCKER_HOST (ssh alias of the Linux docker host) is not set; see scripts/local-gate/local-gate.env.example}
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
build_host=${GATE_INTEROP_BUILD_HOST:-$host}
SSHO=(-o BatchMode=yes -o RemoteCommand=none -o RequestTTY=no -o ServerAliveInterval=30 -o ServerAliveCountMax=6)
SSH=(ssh "${SSHO[@]}" "$host")
SSHB=(ssh "${SSHO[@]}" "$build_host")
started=$SECONDS
mkdir -p "$GATE_LANE_DIR/results"
sha12=${GATE_COMMIT:0:12}
runid=$sha12-$$
remote_out="\$HOME/ditchoom-gate/interop-out/$runid"
lg_remote="\$HOME/ditchoom-gate/in/lg-remote-$runid"
peers_json=$GATE_SRC/test-harness/quic-interop/peers.json

case "$GATE_MODE" in
  quick) peers="quic-go ngtcp2"; tests="handshake,transfer,retry,multiplexing" ;;
  standard) peers="quic-go ngtcp2 quiche picoquic"; tests="-" ;;
  full) peers=$(jq -r '.peers | keys[]' "$peers_json" | grep -v -x -e chrome -e haproxy | tr '\n' ' '); tests="-" ;;
esac
[ -n "${GATE_INTEROP_PEERS:-}" ] && peers=${GATE_INTEROP_PEERS//,/ }
[ -n "${GATE_INTEROP_TESTS:-}" ] && tests=$GATE_INTEROP_TESTS
cells=""
for p in $peers; do
  roles=$(jq -r --arg p "$p" '.peers[$p] | join(" ")' "$peers_json")
  case " $roles " in *" server "*) cells="$cells our-client:$p" ;; esac
  case " $roles " in *" client "*) cells="$cells our-server:$p" ;; esac
done
[ -n "${GATE_INTEROP_CELLS:-}" ] && cells=" ${GATE_INTEROP_CELLS//,/ }"
gate_log "interop lane: $GATE_MODE; cells:$cells; tests: $tests"

# Only what this run started: its containers carry its label (remote/interop-run.sh).
cleanup() { "${SSH[@]}" "docker ps -aq --filter label=ditchoom-gate-run=$runid | xargs -r docker rm -f >/dev/null 2>&1; rm -rf $lg_remote"; "${SSHB[@]}" "rm -rf $lg_remote" 2>/dev/null; }
trap 'gate_run_cleanups' EXIT
trap 'gate_log interrupted; exit 143' TERM INT
gate_on_cleanup cleanup

gate_archive "$GATE_LANE_DIR/src.tgz" || { gate_verdict error "git archive failed"; exit 1; }
hosts=("$host"); [ "$build_host" = "$host" ] || hosts+=("$build_host")
for h in "${hosts[@]}"; do
  ssh "${SSHO[@]}" "$h" 'mkdir -p ~/ditchoom-gate/in' || { gate_verdict error "cannot reach the Linux docker host $h"; exit 1; }
  ssh "${SSHO[@]}" "$h" "cat > ~/ditchoom-gate/in/interop-src-$sha12.tgz" < "$GATE_LANE_DIR/src.tgz" || { gate_verdict error "upload failed"; exit 1; }
done
# The gate's own remote scripts come from this checkout, not from the commit under test (an older commit has none).
for h in "${hosts[@]}"; do
  ssh "${SSHO[@]}" "$h" "rm -rf $lg_remote && mkdir -p $lg_remote && tar -xf - -C $lg_remote" \
    < <(tar -cf - -C "$here/remote" interop-cells.sh interop-jobs.py interop-runner.Dockerfile) || { gate_verdict error "upload failed"; exit 1; }
done
# 1. our endpoint image and the runner image, on the build host; 2. streamed to the docker host when that is another machine.
"${SSHB[@]}" "GATE_LG_REMOTE=$lg_remote GATE_MAX_WORKERS=$(gate_gradle_workers) GATE_GRADLE_EXTRA='${GATE_GRADLE_EXTRA:-}' nice -n 10 bash -s -- \$HOME/ditchoom-gate/in/interop-src-$sha12.tgz" \
  < "$here/remote/interop-build.sh" 2>&1 | sed 's/^/[interop-build] /'
[ "${PIPESTATUS[0]}" = 0 ] || { gate_verdict error "building the endpoint image failed"; exit 1; }
if [ "$build_host" != "$host" ]; then
  gate_log "streaming the endpoint and runner images to the docker host"
  "${SSHB[@]}" 'docker save ditchoom-gate-interop:local ditchoom-gate-runner:current' | "${SSH[@]}" 'docker load' >/dev/null \
    || { gate_verdict error "streaming the endpoint and runner images failed"; exit 1; }
fi
env_remote="GATE_INTEROP_CPUS=${GATE_INTEROP_CPUS:-} GATE_INTEROP_CLEAN_IMAGES=${GATE_INTEROP_CLEAN_IMAGES:-0} GATE_INTEROP_MIN_FREE_GB=${GATE_INTEROP_MIN_FREE_GB:-10} GATE_INTEROP_KEEP_LOGS=${GATE_INTEROP_KEEP_LOGS:-0} GATE_INTEROP_NOFILE=${GATE_INTEROP_NOFILE:-1048576} GATE_INTEROP_PARALLEL=${GATE_INTEROP_PARALLEL:-1} GATE_INTEROP_SERIAL_TESTS=${GATE_INTEROP_SERIAL_TESTS-goodput,longrtt,blackhole,handshakeloss,transferloss,handshakecorruption,transfercorruption,rebind-port,rebind-addr} GATE_INTEROP_SLOT_CPUS=${GATE_INTEROP_SLOT_CPUS:-} GATE_INTEROP_RUNID=$runid GATE_LG_REMOTE=$lg_remote"
"${SSH[@]}" "$env_remote nice -n 10 bash -s -- \$HOME/ditchoom-gate/in/interop-src-$sha12.tgz $remote_out '$tests' $cells" \
  < "$here/remote/interop-run.sh" 2>&1 | sed 's/^/[interop] /'
rc=${PIPESTATUS[0]}
gate_log "remote exit $rc"
"${SSH[@]}" "cd $remote_out 2>/dev/null && tar -cf - ." | tar -xf - -C "$GATE_LANE_DIR/results" 2>/dev/null
[ ! -s "$GATE_LANE_DIR/results/rig.txt" ] || gate_log "rig: $(cat "$GATE_LANE_DIR/results/rig.txt")"
if [ -s "$GATE_LANE_DIR/results/rig-fault.txt" ]; then
  "${SSH[@]}" "rm -rf $remote_out ~/ditchoom-gate/in/interop-src-$sha12.tgz" >/dev/null 2>&1
  gate_verdict error "RIG FAULT, no cell ran: $(cat "$GATE_LANE_DIR/results/rig-fault.txt")"
  exit 1
fi
"${SSH[@]}" "rm -rf $remote_out ~/ditchoom-gate/in/interop-src-$sha12.tgz" >/dev/null 2>&1

# Judge. A partial run is judged on the cells it ran: a copy of the expectations with only those peers and tests.
exp=$GATE_SRC/test-harness/quic-interop/expectations.json
judge_exp=$exp
if [ "$GATE_MODE" != full ]; then
  judge_exp=$GATE_LANE_DIR/expectations-subset.json
  python3 -I - "$exp" "$judge_exp" "$tests" "$peers" "${GATE_INTEROP_CELLS:+$cells}" <<'PY'
import json, sys
exp, out, tests, peers, cells = sys.argv[1:6]
keep_cells = set(cells.split())
keep_tests = None if tests == "-" else set(tests.split(","))
keep_peers = set(peers.split())
e = json.load(open(exp))
sub = {}
for direction, by_peer in e.items():
    # The extra cells (migrating client, raised streams) run only when every test does.
    if keep_tests is not None and direction not in ("our-client", "our-server") and isinstance(by_peer, dict):
        continue
    if not isinstance(by_peer, dict):
        sub[direction] = by_peer
        continue
    sub[direction] = {p: ({t: v for t, v in ts.items() if keep_tests is None or t in keep_tests} if isinstance(ts, dict) else ts)
                      for p, ts in by_peer.items() if p in keep_peers and (not keep_cells or f"{direction}:{p}" in keep_cells)}
json.dump(sub, open(out, "w"), indent=1)
PY
fi
python3 "$GATE_SRC/.github/scripts/quic-interop-gate.py" judge "$judge_exp" "$GATE_LANE_DIR/results" --stale=fail > "$GATE_LANE_DIR/judge.md" 2>&1
jrc=$?
sed -n '1p;3p' "$GATE_LANE_DIR/judge.md" | tee -a "$GATE_LANE_DIR/lane.log"

python3 -I - "$GATE_LANE_DIR/results" "$GATE_LANE_DIR/junit-summary.json" "$jrc" "$((SECONDS - started))" <<'PY'
import glob, json, sys
res, out, jrc, secs = sys.argv[1:5]
p = f = s = 0
for path in glob.glob(res + "/*__*.json"):
    if path.endswith(".evidence.json"):
        continue
    try:
        d = json.load(open(path))
    except Exception:
        continue
    for r in (d.get("results") or [[]])[0]:
        v = r.get("result")
        if v == "succeeded":
            p += 1
        elif v == "unsupported":
            s += 1
        else:
            f += 1
json.dump({"schema": 1, "job": "QUIC interop", "lane": "interop", "verdict": "passed" if jrc == "0" else "failed",
           "totals": {"passed": p, "failed": f, "skipped": s, "flaky": 0, "seconds": float(secs)}, "tasks": [], "failures": [],
           "failures_omitted": 0, "evidence": [], "job_url": "", "run_url": ""}, open(out, "w"), indent=1)
PY
verdict=passed
[ "$jrc" = 0 ] && [ "$rc" = 0 ] || verdict=failed
ls "$GATE_LANE_DIR/results"/*.json >/dev/null 2>&1 || verdict=error
gate_verdict "$verdict" "judge exit $jrc, runner exit $rc; $(sed -n 3p "$GATE_LANE_DIR/judge.md" | cut -c1-160)"

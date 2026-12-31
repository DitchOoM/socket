#!/usr/bin/env bash
#
# Tests for the interop runner's patches that quic-interop-pins.py apply makes to the vendored docker-compose.yml, and for
# the job split of the local gate's parallel mode (scripts/local-gate/remote/interop-jobs.py).
#   - the server and the client run under docker's init (`init: true`), so the SIGTERM compose sends them reaches an
#     entrypoint that is not PID 1 (otherwise every test waits the 10 s of `up --timeout 10` for such a peer's server);
#   - apply still fails loudly when the compose file no longer has the service it patches;
#   - the parallel mode's jobs: serial tests apart from the others, extras with the parallel job, none for an explicit list.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$here/../../.."
pins="$here/../quic-interop-pins.py"
jobs="$root/scripts/local-gate/remote/interop-jobs.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

check() { # <name> <condition: 0 = holds>
  if [ "$2" = 0 ]; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s\n' "$1"; fi
}

# A copy of the vendored runner, applied with the repo's own pins.
cp -R "$root/test-harness/quic-interop/runner" "$tmp/runner"
python3 -I "$pins" apply "$root/test-harness/quic-interop/peer-images.json" "$tmp/runner" >/dev/null
compose="$tmp/runner/docker-compose.yml"
for service in server client; do
  grep -A1 "container_name: $service\$" "$compose" | grep -q '^    init: true$'
  check "$service runs under init" $?
done
[ "$(grep -c '^    init: true$' "$compose")" = 2 ]
check "only the server and the client run under init" $?
# The sim and the iperf endpoints are as the runner has them.
! grep -A1 'container_name: sim$' "$compose" | grep -q init
check "sim is untouched" $?

# The rebinding tests move the client after its handshake, not inside it.
[ "$(grep -c -- '--first-rebind=2s --rebind-freq=5s' "$tmp/runner/testcases_quic.py")" = 1 ] && ! grep -q -- '--first-rebind=1s' "$tmp/runner/testcases_quic.py"
check "the first rebinding is 2 s in" $?
cp -R "$root/test-harness/quic-interop/runner" "$tmp/runner3"
sed -i.bak 's/--first-rebind=1s/--first-rebind=3s/' "$tmp/runner3/testcases_quic.py" && rm "$tmp/runner3/testcases_quic.py.bak"
python3 -I "$pins" apply "$root/test-harness/quic-interop/peer-images.json" "$tmp/runner3" >/dev/null 2>&1
[ $? -ne 0 ]
check "apply fails when the runner names another time for the first rebinding" $?

# A compose file without a client service: apply refuses.
cp -R "$root/test-harness/quic-interop/runner" "$tmp/runner2"
sed -i.bak 's/container_name: client$/container_name: other/' "$tmp/runner2/docker-compose.yml" && rm "$tmp/runner2/docker-compose.yml.bak"
python3 -I "$pins" apply "$root/test-harness/quic-interop/peer-images.json" "$tmp/runner2" >/dev/null 2>&1
[ $? -ne 0 ]
check "apply fails without the client service" $?

# The job split.
peers="$root/test-harness/quic-interop/peers.json"
python3 -I "$jobs" "$peers" "$tmp/q1" "" "goodput,longrtt,rebind-port" our-client:a our-server:b
[ "$(ls "$tmp/q1/q-parallel" | tr '\n' ' ')" = "000p-our-client-a 001p-our-server-b " ]
check "a parallel job per cell" $?
[ "$(ls "$tmp/q1/q-serial" | tr '\n' ' ')" = "000s-our-client-a 001s-our-server-b " ]
check "a serial job per cell" $?
read -r _ _ extras ts < "$tmp/q1/q-parallel/000p-our-client-a"
[ "$extras" = 1 ] && ! grep -qE '(^|,)(goodput|longrtt|rebind-port)(,|$)' <<<"$ts" && grep -q 'handshake' <<<"$ts"
check "the parallel job has the extras and none of the serial tests" $?
read -r _ _ extras ts < "$tmp/q1/q-serial/000s-our-client-a"
[ "$extras" = 0 ] && [ "$(tr ',' '\n' <<<"$ts" | sort | tr '\n' ' ')" = "goodput longrtt rebind-port " ]
check "the serial job has exactly the serial tests" $?
# Every test of peers.json is in exactly one job of a cell.
all=$( { tr ',' '\n' <<<"$(sed 's/.*[0-9] //' "$tmp/q1/q-parallel/000p-our-client-a")"; tr ',' '\n' <<<"$(sed 's/.*[0-9] //' "$tmp/q1/q-serial/000s-our-client-a")"; } | sort | tr '\n' ' ')
want=$(python3 -I -c 'import json,sys;print(" ".join(sorted(json.load(open(sys.argv[1]))["tests"].split(","))) + " ")' "$peers")
[ "$all" = "$want" ]
check "the jobs of a cell together run every test once" $?
# An explicit test list: no extras, and no serial job when it names no serial test.
python3 -I "$jobs" "$peers" "$tmp/q2" "handshake,transfer" "goodput" our-client:a
read -r _ _ extras ts < "$tmp/q2/q-parallel/000p-our-client-a"
[ "$extras" = 0 ] && [ "$ts" = "handshake,transfer" ] && [ -z "$(ls "$tmp/q2/q-serial")" ]
check "an explicit list has no extras and no empty serial job" $?
# No serial tests: everything in parallel.
python3 -I "$jobs" "$peers" "$tmp/q3" "" "" our-server:a
[ -z "$(ls "$tmp/q3/q-serial")" ] && [ "$(ls "$tmp/q3/q-parallel")" = "000p-our-server-a" ]
check "no serial tests, no serial job" $?
python3 -I "$jobs" "$peers" "$tmp/q4" "" "" bogus >/dev/null 2>&1
[ $? -ne 0 ]
check "a word that is not a cell is refused" $?

echo "quic-interop-pins: $pass passed, $fail failed"
[ "$fail" -eq 0 ]

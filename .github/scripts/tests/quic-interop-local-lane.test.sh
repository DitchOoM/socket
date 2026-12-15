#!/usr/bin/env bash
#
# Tests for what the local gate's interop lane shares with quic-interop-gate.yaml:
#   - the migrating cell's .summary file is written by one script (quic-interop-migration-summary.sh) that the workflow's Run
#     step and scripts/local-gate/remote/interop-cells.sh both call, and without that file the judge fails the cell with
#     "no MIGRATION-SUMMARY" (the lane once skipped it: 13 false regressions in a full run);
#   - the judge is given only the cells the lane planned (interop-judge-subset.py): chrome and haproxy, which the lane never
#     runs, are named "not run locally" and not reported missing, while a planned cell that left no result still fails as MISSING;
#   - the job split names an extra run given alone as one job.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$here/../../.."
gate="$here/../quic-interop-gate.py"
summary="$here/../quic-interop-migration-summary.sh"
subset="$root/scripts/local-gate/interop-judge-subset.py"
cells_sh="$root/scripts/local-gate/remote/interop-cells.sh"
workflow="$root/.github/workflows/quic-interop-gate.yaml"
jobs="$root/scripts/local-gate/remote/interop-jobs.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

check() { # <name> <condition: 0 = holds>
  if [ "$2" = 0 ]; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s\n' "$1"; fi
}

runner() { # <file> <abbr:result>...
  local file=$1
  shift
  local tests="" results=""
  for cell in "$@"; do
    local abbr=${cell%%:*} result=${cell#*:}
    tests+="\"$abbr\":{\"name\":\"$abbr\"},"
    results+="{\"abbr\":\"$abbr\",\"result\":\"$result\"},"
  done
  printf '{"servers":["s"],"clients":["c"],"tests":{%s},"results":[[%s]],"measurements":[[]]}' "${tests%,}" "${results%,}" >"$file"
}

# ---- the shared summary script ----
mkdir -p "$tmp/logs/x/transfer" "$tmp/logs-none/x/transfer"
printf 'noise\nMIGRATION-SUMMARY attempted=6 succeeded=6 consecutive=6 firstUnmoved=none\nMIGRATION-SUMMARY later\n' >"$tmp/logs/x/transfer/output.txt"
printf 'noise only\n' >"$tmp/logs-none/x/transfer/output.txt"
bash "$summary" "$tmp/logs" "$tmp/with.summary"
[ "$(cat "$tmp/with.summary")" = "MIGRATION-SUMMARY attempted=6 succeeded=6 consecutive=6 firstUnmoved=none" ]
check "the summary is the first MIGRATION-SUMMARY line" $?
bash "$summary" "$tmp/logs-none" "$tmp/none.summary"
[ -e "$tmp/none.summary" ] && [ ! -s "$tmp/none.summary" ]
check "no summary line writes an empty file, still succeeding" $?
bash "$summary" "$tmp/does-not-exist" "$tmp/gone.summary"
[ $? = 0 ] && [ -e "$tmp/gone.summary" ] && [ ! -s "$tmp/gone.summary" ]
check "a missing logs directory writes an empty file" $?

# CI and the lane write the file with that one script.
grep -q 'quic-interop-migration-summary.sh.*logs-migrating.*our-client-migrating__\${PEER}.summary' "$workflow"
check "the workflow's Run step writes the summary with the shared script" $?
grep -q 'quic-interop-migration-summary.sh" "\$I/logs-migrating" "\$RESULTS/our-client-migrating__\${PEER}.summary"' "$cells_sh"
check "the lane's cells script writes the summary with the shared script" $?
! grep -q "MIGRATION-SUMMARY" "$workflow" "$cells_sh"
check "neither the workflow nor the lane greps for the summary itself" $?

# The judge: a migrating cell without the .summary file is a failure, with it a pass.
cat >"$tmp/exp-mig.json" <<'EOF'
{"our-client-migrating": {"peer": {"transfer": "pass", "active-migration": "pass"}}}
EOF
mkdir "$tmp/res-mig"
runner "$tmp/res-mig/our-client-migrating__peer.json" transfer:succeeded
python3 "$gate" judge "$tmp/exp-mig.json" "$tmp/res-mig" --stale=fail >"$tmp/out" 2>&1
rc=$?
[ "$rc" != 0 ] && grep -q "no MIGRATION-SUMMARY" "$tmp/out"
check "the judge fails a migrating cell with no summary file" $?
cp "$tmp/with.summary" "$tmp/res-mig/our-client-migrating__peer.summary"
python3 "$gate" judge "$tmp/exp-mig.json" "$tmp/res-mig" --stale=fail >"$tmp/out" 2>&1
check "the judge passes it with the summary file" $?

# ---- the judged subset ----
cat >"$tmp/exp.json" <<'EOF'
{
  "our-client": {"quic-go": {"handshake": "pass", "transfer": "pass"}, "haproxy": {"handshake": "pass"}},
  "our-client-migrating": {"quic-go": {"transfer": "pass", "active-migration": "pass"}, "haproxy": {"transfer": "pass"}},
  "our-server": {"quic-go": {"handshake": "pass"}, "chrome": {"handshake": "pass"}},
  "our-server-raised-streams": {"quic-go": {"multiplexing": "pass"}, "chrome": {"multiplexing": "pass"}},
  "windows-x64-our-client": {"quic-go": {"handshake": "pass"}}
}
EOF
python3 -I "$subset" "$tmp/exp.json" "$tmp/sub.json" - "our-client:quic-go our-server:quic-go" >"$tmp/said"
[ "$(cat "$tmp/said")" = "not run locally, CI covers these: chrome, haproxy" ]
check "the lane names the peers it never runs" $?
python3 - "$tmp/sub.json" <<'EOF'
import json, sys
s = json.load(open(sys.argv[1]))
ok = sorted(s) == ["our-client", "our-client-migrating", "our-server", "our-server-raised-streams"] \
    and all(list(v) == ["quic-go"] for v in s.values())
sys.exit(0 if ok else 1)
EOF
check "the subset holds the planned cells and their extras, no chrome, no haproxy, no other lane" $?
python3 -I "$subset" "$tmp/exp.json" "$tmp/sub-t.json" "handshake" "our-client:quic-go" >/dev/null
python3 - "$tmp/sub-t.json" <<'EOF'
import json, sys
s = json.load(open(sys.argv[1]))
sys.exit(0 if s == {"our-client": {"quic-go": {"handshake": "pass"}}} else 1)
EOF
check "a test list keeps only those tests and drops the extra cells" $?
python3 -I "$subset" "$tmp/exp.json" "$tmp/sub-h.json" - "our-client:haproxy" >"$tmp/said"
grep -q '"haproxy"' "$tmp/sub-h.json" && ! grep -q 'haproxy' "$tmp/said"
check "a peer the run asked for is judged and not called 'not run locally'" $?

# Judge on the subset: all planned cells present passes; a planned cell with no result fails as MISSING.
mkdir "$tmp/res"
runner "$tmp/res/our-client__quic-go.json" handshake:succeeded transfer:succeeded
runner "$tmp/res/our-client-migrating__quic-go.json" transfer:succeeded
cp "$tmp/with.summary" "$tmp/res/our-client-migrating__quic-go.summary"
runner "$tmp/res/our-server__quic-go.json" handshake:succeeded
runner "$tmp/res/our-server-raised-streams__quic-go.json" multiplexing:succeeded
python3 -I "$subset" "$tmp/exp.json" "$tmp/sub.json" - "our-client:quic-go our-server:quic-go" >/dev/null
python3 "$gate" judge "$tmp/sub.json" "$tmp/res" --stale=fail >"$tmp/out" 2>&1
check "every planned cell ran: the judge passes" $?
! grep -qE 'haproxy|chrome|MISSING' "$tmp/out"
check "the judge's report does not mention haproxy, chrome or MISSING" $?
python3 "$gate" judge "$tmp/exp.json" "$tmp/res" --stale=fail >"$tmp/out" 2>&1
[ $? != 0 ] && grep -q "MISSING.*haproxy" "$tmp/out"
check "the unfiltered expectations do report haproxy missing (the old full run)" $?
rm "$tmp/res/our-server__quic-go.json" "$tmp/res/our-server-raised-streams__quic-go.json"
python3 "$gate" judge "$tmp/sub.json" "$tmp/res" --stale=fail >"$tmp/out" 2>&1
[ $? != 0 ] && grep -q "MISSING.*our-server.*quic-go" "$tmp/out"
check "a planned cell that did not run still fails as MISSING" $?
rm "$tmp/res/our-client-migrating__quic-go.json"
python3 "$gate" judge "$tmp/sub.json" "$tmp/res" --stale=fail >"$tmp/out" 2>&1
[ $? != 0 ] && grep -q "MISSING.*our-client-migrating" "$tmp/out"
check "an extra cell that did not run still fails as MISSING" $?

# ---- an extra run given alone ----
python3 -I "$jobs" "$root/test-harness/quic-interop/peers.json" "$tmp/q" "" "rebind-port" our-client-migrating:quic-go our-server-raised-streams:quiche >/dev/null
[ "$(cat "$tmp/q/q-parallel/000p-our-client-migrating-quic-go")" = "000p-our-client-migrating-quic-go our-client-migrating:quic-go 0 transfer" ] \
  && [ "$(cat "$tmp/q/q-parallel/001p-our-server-raised-streams-quiche")" = "001p-our-server-raised-streams-quiche our-server-raised-streams:quiche 0 multiplexing" ] \
  && [ -z "$(ls "$tmp/q/q-serial")" ]
check "an extra run alone is one parallel job" $?

printf 'quic-interop-local-lane: %d passed, %d failed\n' "$pass" "$fail"
[ "$fail" = 0 ]

#!/usr/bin/env bash
#
# Tests for quic-interop-gate.py: a passing cell expected to pass is fine, a regression fails the gate unless
# its retry passed, a known failure that starts passing is stale (a warning by default, a failure with
# --stale=fail), a cell with no expectation and an expected peer that never ran both fail, the migration
# pseudo-test follows the client's summary line, --record writes today's results back, and a failure whose
# expectation carries a signature is accepted only when the cell's evidence shows it.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../quic-interop-gate.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

runner() { # <file> <abbr:result>...
  local file=$1
  shift
  local tests="" results=""
  for cell in "$@"; do
    local abbr=${cell%%:*} result=${cell#*:}
    tests+="\"$abbr\":{\"name\":\"$abbr\"},"
    results+="{\"abbr\":\"$abbr\",\"result\":$([ "$result" = null ] && echo null || echo "\"$result\"")},"
  done
  printf '{"servers":["s"],"clients":["c"],"tests":{%s},"results":[[%s]],"measurements":[[]]}' "${tests%,}" "${results%,}" >"$file"
}

expect() { # <name> <output> <line-that-must-appear>
  if grep -qF -- "$3" <<<"$2"; then
    pass=$((pass + 1))
  else
    fail=$((fail + 1))
    printf 'FAIL %s: missing line\n    %s\n  in output:\n%s\n' "$1" "$3" "$2"
  fi
}

expect_rc() { # <name> <actual> <expected>
  if [ "$2" = "$3" ]; then
    pass=$((pass + 1))
  else
    fail=$((fail + 1))
    printf 'FAIL %s: exit %s, expected %s\n' "$1" "$2" "$3"
  fi
}

cat >"$tmp/exp.json" <<'EOF'
{
  "our-client": {"peer": {"handshake": "pass", "transfer": "pass", "zerortt": {"known-failure": "the peer sends no ticket"}, "retry": "unsupported"}},
  "our-server": {"gone": {"handshake": "pass"}},
  "our-client-migrating": {"peer": {"transfer": "pass", "active-migration": "pass"}}
}
EOF

# All as expected.
mkdir "$tmp/ok"
runner "$tmp/ok/our-client__peer.json" handshake:succeeded transfer:succeeded zerortt:failed retry:unsupported
runner "$tmp/ok/our-client-migrating__peer.json" transfer:succeeded
echo "MIGRATION-SUMMARY attempted=6 succeeded=6 consecutive=6 firstUnmoved=none" >"$tmp/ok/our-client-migrating__peer.summary"
runner "$tmp/ok/our-server__gone.json" handshake:succeeded
out="$(python3 "$script" judge "$tmp/exp.json" "$tmp/ok")"
expect_rc "as expected passes" $? 0
expect "as expected says zero failing" "$out" "0 failing the gate"
expect "heading carries the verdict" "$out" "## ✅ QUIC interop gate — all cells as expected"
expect "matrix: pass, known failure, unsupported" "$out" "| peer | ✅ | ⏭️ | ✅ | ⚠️ |"

# A regression, and the retry list names it.
mkdir "$tmp/reg"
cp "$tmp/ok/"* "$tmp/reg/"
runner "$tmp/reg/our-client__peer.json" handshake:succeeded transfer:failed zerortt:failed retry:unsupported
out="$(python3 "$script" retry "$tmp/exp.json" our-client peer "$tmp/reg/our-client__peer.json")"
expect "retry lists only the expected pass that failed" "$out" "transfer"
out="$(python3 "$script" judge "$tmp/exp.json" "$tmp/reg")"
expect_rc "a regression fails" $? 1
expect "regression heading" "$out" "## ❌ QUIC interop gate — 1 failing"
expect "matrix marks the regression" "$out" "| peer | ✅ | ⏭️ | ❌ | ⚠️ |"
expect "a regression is named" "$out" "| REGRESSION | our-client | peer | transfer | failed | pass |"

# The retry passed: accepted and reported.
runner "$tmp/reg/our-client__peer.retry" transfer:succeeded
out="$(python3 "$script" judge "$tmp/exp.json" "$tmp/reg")"
expect_rc "a passing retry is accepted" $? 0
expect "a passing retry is reported" "$out" "| passed on retry | our-client | peer | transfer | retried | pass |"

# A run in which every test was skipped (the peer's image never pulled, so the runner found it not compliant) is the cell
# failing to run, not a result. A test the peer declares unsupported is a verdict: a run of only those ran.
mkdir "$tmp/ran"
runner "$tmp/ran/skipped.json" handshake:null transfer:null
out="$(python3 "$script" ran "$tmp/ran/skipped.json")"
expect_rc "a run in which every test was skipped did not run" $? 1
expect "the skipped tests are counted" "$out" "no test ran: 2 of 2 skipped"
runner "$tmp/ran/unsupported.json" handshake:unsupported transfer:unsupported
python3 "$script" ran "$tmp/ran/unsupported.json" >/dev/null
expect_rc "a run of only unsupported tests ran" $? 0
runner "$tmp/ran/one.json" handshake:failed transfer:null
python3 "$script" ran "$tmp/ran/one.json" >/dev/null
expect_rc "a run with one verdict ran" $? 0

# A known failure that passes is stale: a warning, or a failure with --stale=fail.
mkdir "$tmp/stale"
cp "$tmp/ok/"* "$tmp/stale/"
runner "$tmp/stale/our-client__peer.json" handshake:succeeded transfer:succeeded zerortt:succeeded retry:unsupported
out="$(python3 "$script" judge "$tmp/exp.json" "$tmp/stale")"
expect_rc "stale warns by default" $? 0
expect "stale is named" "$out" "| STALE | our-client | peer | zerortt | succeeded | known-failure | the peer sends no ticket |"
python3 "$script" judge "$tmp/exp.json" "$tmp/stale" --stale=fail >/dev/null
expect_rc "stale fails when asked" $? 1

# A cell with no expectation, and an expected peer that never ran.
mkdir "$tmp/new"
cp "$tmp/ok/"* "$tmp/new/"
rm "$tmp/new/our-server__gone.json"
runner "$tmp/new/our-server__fresh.json" handshake:succeeded
out="$(python3 "$script" judge "$tmp/exp.json" "$tmp/new")"
expect_rc "new and missing fail" $? 1
expect "a new cell is named" "$out" "| NEW | our-server | fresh | handshake | succeeded | absent |"
expect "a missing peer is named" "$out" "| MISSING | our-server | gone | * | not run |"

# The migration pseudo-test follows the summary: a refused move fails it, no summary fails it.
mkdir "$tmp/mig"
cp "$tmp/ok/"* "$tmp/mig/"
echo "MIGRATION-SUMMARY attempted=6 succeeded=1 consecutive=1 firstUnmoved=move 2: NoSpareConnectionId" >"$tmp/mig/our-client-migrating__peer.summary"
out="$(python3 "$script" judge "$tmp/exp.json" "$tmp/mig")"
expect_rc "a refused move fails the migration cell" $? 1
expect "the refusal is shown" "$out" "| REGRESSION | our-client-migrating | peer | active-migration | failed | pass | MIGRATION-SUMMARY attempted=6 succeeded=1"
rm "$tmp/mig/our-client-migrating__peer.summary"
out="$(python3 "$script" judge "$tmp/exp.json" "$tmp/mig")"
expect "no summary is a failed migration cell" "$out" "no MIGRATION-SUMMARY"

# --record writes today's results, keeping the reason of a known failure that still fails.
python3 "$script" judge "$tmp/exp.json" "$tmp/reg" --record="$tmp/recorded.json" >/dev/null
expect_rc "record never fails" $? 0
expect "record keeps a known failure's reason" "$(cat "$tmp/recorded.json")" '"known-failure": "the peer sends no ticket"'
expect "record writes a pass" "$(cat "$tmp/recorded.json")" '"handshake": "pass"'

# A native lane's cells carry a lane prefix; a run of one lane is not judged MISSING for another lane's rows.
mkdir "$tmp/lane"
runner "$tmp/lane/macos-arm64-our-client__quic-go.json" handshake:succeeded
runner "$tmp/lane/macos-arm64-our-client-migrating__quic-go.json" transfer:succeeded
echo "MIGRATION-SUMMARY attempted=6 succeeded=6 consecutive=6 firstUnmoved=none" >"$tmp/lane/macos-arm64-our-client-migrating__quic-go.summary"
cat >"$tmp/lane-exp.json" <<'EOF2'
{
  "our-client": {"peer": {"handshake": "pass"}},
  "macos-arm64-our-client": {"quic-go": {"handshake": "pass"}},
  "macos-arm64-our-client-migrating": {"quic-go": {"transfer": "pass", "active-migration": "pass"}}
}
EOF2
out="$(python3 "$script" judge "$tmp/lane-exp.json" "$tmp/lane")"
expect_rc "a lane's run is judged on its own rows" $? 0
expect "a lane's run counts its cells" "$out" "3 cells; 0 failing the gate"

# Signatures: a known failure or flaky cell that carries one is accepted only when the cell's evidence shows
# that failure; any other failure is a regression, and an entry the gate cannot judge stops it.
evidence() { # <file> <direction> <peer> <test> <tests-json-body>
  printf '{"direction":"%s","peer":"%s","tests":{"%s":%s}}' "$2" "$3" "$4" "$5" >"$1"
}
conn() { # <initial limit> <max_streams sent> <peer streams opened> <close code or none> <remote disable_active_migration>
  local closes='[]'
  [ "$4" != none ] && closes="[{\"space\":\"transport\",\"code\":$4}]"
  printf '{"qlog":"q.sqlog","local_initial_max_streams_bidi":%s,"max_streams_bidi_sent":%s,"peer_bidi_streams_opened":%s,"local_closes":%s,"remote_disable_active_migration":%s}' "$1" "$2" "$3" "$closes" "$5"
}
cat >"$tmp/sig-exp.json" <<'EOF2'
{
  "our-server": {"x": {"multiplexing": {"known-failure": {"why": "peer: opens past our limit", "signature": {"kind": "peer-exceeded-stream-limit"}}},
                       "transfer": {"flaky": "cause not yet determined"}}},
  "our-server-raised-streams": {"x": {"multiplexing": "pass"}},
  "our-client-migrating": {"p": {"transfer": {"flaky": {"why": "peer: crashes", "signature": {"kind": "peer-process-died", "signal": "SIGSEGV"}}},
                                 "active-migration": {"known-failure": {"why": "peer: forbids", "signature": {"kind": "migration-refused-peer-forbids"}}}}}
}
EOF2
mkdir "$tmp/sig"
runner "$tmp/sig/our-server__x.json" multiplexing:failed transfer:failed
runner "$tmp/sig/our-server-raised-streams__x.json" multiplexing:succeeded
runner "$tmp/sig/our-client-migrating__p.json" transfer:failed
echo "MIGRATION-SUMMARY attempted=6 succeeded=0 consecutive=0 firstUnmoved=move 1: PeerForbids attempts=1" >"$tmp/sig/our-client-migrating__p.summary"
evidence "$tmp/sig/our-server__x.evidence.json" our-server x multiplexing "{\"connections\":[$(conn 100 0 101 4 false)],\"exits\":{\"client\":0},\"migrations\":[]}"
evidence "$tmp/sig/our-client-migrating__p.evidence.json" our-client-migrating p transfer \
  "{\"connections\":[$(conn 100 0 0 none true)],\"exits\":{\"server\":139},\"migrations\":[{\"attempted\":6,\"succeeded\":0,\"first_unmoved\":\"PeerForbids\"}]}"
out="$(python3 "$script" judge "$tmp/sig-exp.json" "$tmp/sig" --stale=fail)"
expect_rc "failures that match their signatures pass" $? 0
expect "a matched stream-limit signature is shown" "$out" "| known-failure (signature) | our-server | x | multiplexing | failed | known-failure | peer opened 101 bidi streams, allowed 100; we closed 0x4 |"
expect "a matched crash signature is shown" "$out" "| flaky (signature) | our-client-migrating | p | transfer | failed | flaky | peer server exited with 139 (SIGSEGV) |"
expect "a matched PeerForbids signature is shown" "$out" "| known-failure (signature) | our-client-migrating | p | active-migration | failed | known-failure | peer sets disable_active_migration; our first move: PeerForbids |"
expect "a failure without a signature is reported unproven" "$out" "| flaky (unproven) | our-server | x | transfer | failed | flaky | cause not yet determined |"
expect "the unproven count is shown" "$out" "1 unproven expectations (any failure accepted)"
expect "each unproven entry is listed by name" "$out" "| our-server | x | transfer | flaky | cause not yet determined |"
expect "the raised-streams direction is a cell" "$out" "5 cells; 0 failing the gate"

# The same failures, shown differently: each is a regression.
evidence "$tmp/sig/our-server__x.evidence.json" our-server x multiplexing "{\"connections\":[$(conn 100 150 101 4 false)],\"exits\":{\"client\":0},\"migrations\":[]}"
evidence "$tmp/sig/our-client-migrating__p.evidence.json" our-client-migrating p transfer \
  "{\"connections\":[$(conn 100 0 0 none false)],\"exits\":{\"server\":1},\"migrations\":[{\"attempted\":6,\"succeeded\":0,\"first_unmoved\":\"PeerForbids\"}]}"
out="$(python3 "$script" judge "$tmp/sig-exp.json" "$tmp/sig" --stale=fail)"
expect_rc "failures that do not match their signatures fail" $? 1
expect "a stream-limit close within what we allowed is a regression" "$out" "| REGRESSION | our-server | x | multiplexing | failed | known-failure | failed, but not as peer-exceeded-stream-limit"
expect "a peer exit that is not the signal is a regression" "$out" "| REGRESSION | our-client-migrating | p | transfer | failed | flaky | failed, but not as peer-process-died"
expect "PeerForbids without the peer's parameter is a regression" "$out" "| REGRESSION | our-client-migrating | p | active-migration | failed | known-failure | failed, but not as migration-refused-peer-forbids"
rm "$tmp/sig/our-server__x.evidence.json"
out="$(python3 "$script" judge "$tmp/sig-exp.json" "$tmp/sig" --stale=fail)"
expect "a signature with no evidence is a regression" "$out" "no evidence to check the peer-exceeded-stream-limit signature against"

# A known failure with a signature that passes is stale, and fails the gate.
runner "$tmp/sig/our-server__x.json" multiplexing:succeeded transfer:succeeded
python3 "$script" judge "$tmp/sig-exp.json" "$tmp/sig" --stale=fail >/dev/null
expect_rc "a signed known failure that passes is stale" $? 1

# An entry the gate cannot judge stops it.
sed 's/"peer-exceeded-stream-limit"/"something-else"/' "$tmp/sig-exp.json" >"$tmp/bad-exp.json"
python3 "$script" judge "$tmp/bad-exp.json" "$tmp/sig" >/dev/null 2>"$tmp/bad.err"
expect_rc "an unknown signature kind stops the gate" $? 1
expect "the unknown kind is named" "$(cat "$tmp/bad.err")" "unknown signature kind 'something-else'"
sed 's/"signal": "SIGSEGV"/"signal": "SIGWHAT"/' "$tmp/sig-exp.json" >"$tmp/bad-exp.json"
python3 "$script" judge "$tmp/bad-exp.json" "$tmp/sig" >/dev/null 2>"$tmp/bad.err"
expect_rc "an unknown signal stops the gate" $? 1

# A flaky cell with a pass signature accepts each of its two outcomes only with the fingerprint the evidence shows: out
# of ids at the peer's limit when the peer retired nothing unasked, every move when it retired one unasked.
cat >"$tmp/moves-exp.json" <<'EOF2'
{"our-client-migrating": {"m": {"transfer": "pass",
  "active-migration": {"flaky": {"why": "peer: retires unasked or not",
    "signature": {"kind": "migration-out-of-ids-peer-retired-nothing"},
    "pass-signature": {"kind": "migration-peer-retired-unasked"}}}}}}
EOF2
moves_conn() { # <peer unasked retirements>
  printf '{"qlog":"q.sqlog","remote_active_connection_id_limit":5,"peer_unasked_retirements":%s}' "$1"
}
moves_case() { # <name> <summary> <migrations json> <retirements> <expected rc> <line>
  rm -rf "$tmp/moves" && mkdir "$tmp/moves"
  runner "$tmp/moves/our-client-migrating__m.json" transfer:succeeded
  echo "$2" >"$tmp/moves/our-client-migrating__m.summary"
  evidence "$tmp/moves/our-client-migrating__m.evidence.json" our-client-migrating m transfer \
    "{\"connections\":[$(moves_conn "$4")],\"exits\":{},\"migrations\":[$3]}"
  out="$(python3 "$script" judge "$tmp/moves-exp.json" "$tmp/moves" --stale=fail)"
  expect_rc "$1" $? "$5"
  expect "$1 (shown)" "$out" "$6"
}
four='MIGRATION-SUMMARY attempted=6 succeeded=4 consecutive=4 firstUnmoved=move 5: NoSpareConnectionId attempts=5'
four_json='{"attempted":6,"succeeded":4,"first_unmoved":"NoSpareConnectionId"}'
six='MIGRATION-SUMMARY attempted=6 succeeded=6 consecutive=6 firstUnmoved=none'
six_json='{"attempted":6,"succeeded":6}'
moves_case "four moves with no retirement is the failure fingerprint" "$four" "$four_json" 0 0 \
  "| flaky (signature) | our-client-migrating | m | active-migration | failed | flaky | no unasked RETIRE_CONNECTION_ID from the peer; 4 moves, then NoSpareConnectionId at its active_connection_id_limit 5 |"
moves_case "four moves after an unasked retirement is a regression" "$four" "$four_json" 1 1 \
  "| REGRESSION | our-client-migrating | m | active-migration | failed | flaky | failed, but not as migration-out-of-ids-peer-retired-nothing"
moves_case "every move after an unasked retirement is the pass fingerprint" "$six" "$six_json" 1 0 \
  "| flaky (pass signature) | our-client-migrating | m | active-migration | succeeded | flaky | the peer retired 1 id(s) of ours unasked; 6 of 6 moves |"
moves_case "every move with no retirement is a regression" "$six" "$six_json" 0 1 \
  "| REGRESSION | our-client-migrating | m | active-migration | succeeded | flaky | passed, but not as migration-peer-retired-unasked"
moves_case "a third outcome is a regression" \
  'MIGRATION-SUMMARY attempted=6 succeeded=2 consecutive=2 firstUnmoved=move 3: PathNotValidated attempts=1' \
  '{"attempted":6,"succeeded":2,"first_unmoved":"PathNotValidated"}' 0 1 \
  "| REGRESSION | our-client-migrating | m | active-migration | failed | flaky | failed, but not as migration-out-of-ids-peer-retired-nothing"
# A stock quiche server that gives a left path a new id has no path slot for the eighth move; its first six are a cell of their own.
cat >"$tmp/slots-exp.json" <<'EOF2'
{"our-client-migrating": {"q": {"transfer": "pass", "active-migration-first-six": "pass",
  "active-migration": {"known-failure": {"why": "peer: keeps left paths", "signature": {"kind": "migration-peer-kept-left-path"}}}}}}
EOF2
slots_case() { # <name> <succeeded> <first unmoved> <relinked json> <expected rc> <line> [<PATH_CHALLENGEs of the move that hung>]
  rm -rf "$tmp/slots" && mkdir "$tmp/slots"
  runner "$tmp/slots/our-client-migrating__q.json" transfer:succeeded
  echo "MIGRATION-SUMMARY attempted=$(($2 + 1)) succeeded=$2 consecutive=$2 firstUnmoved=move $(($2 + 1)): $3" >"$tmp/slots/our-client-migrating__q.summary"
  evidence "$tmp/slots/our-client-migrating__q.evidence.json" our-client-migrating q transfer \
    "{\"connections\":[{\"qlog\":\"q.sqlog\",\"remote_active_connection_id_limit\":8,\"path_challenges_tx\":70,\"path_challenges_rx\":$2,\"peer_closes\":[]}],\"exits\":{},\"peer_relinked_paths\":$4,\"migrations\":[{\"attempted\":$(($2 + 1)),\"succeeded\":$2,\"first_unmoved\":\"$3\"}],\"moves\":[{\"move\":$(($2 + 1)),\"result\":\"$3\",\"path_challenges_tx\":${7:-6}}]}"
  out="$(python3 "$script" judge "$tmp/slots-exp.json" "$tmp/slots" --stale=fail)"
  expect_rc "$1" $? "$5"
  expect "$1 (shown)" "$out" "$6"
}
relinked='[{"path":0,"from_seq":0,"to_seq":8}]'
slots_case "the eighth move hung on a peer that kept a left path is the known failure" 7 Hung "$relinked" 0 \
  "| known-failure (signature) | our-client-migrating | q | active-migration | failed | known-failure | the peer's log: path ID 0 changed DCID: old seq num 0 new seq num 8; its 8 path slots were full after 7 moves, and move 8 was Hung |"
slots_case "the eighth move hung without the peer's log line is a regression" 7 Hung '[]' 1 \
  "| REGRESSION | our-client-migrating | q | active-migration | failed | known-failure | failed, but not as migration-peer-kept-left-path"
slots_case "the eighth move hung without a probe of ours is a regression whatever the log says" 7 Hung "$relinked" 1 \
  "| REGRESSION | our-client-migrating | q | active-migration | failed | known-failure | failed, but not as migration-peer-kept-left-path" 0
slots_case "the fifth move hung is a regression whatever the log says" 4 Hung "$relinked" 1 \
  "| REGRESSION | our-client-migrating | q | active-migration-first-six | failed | pass | MIGRATION-SUMMARY attempted=5 succeeded=4"
printf '[x TRACE quiche] c0 path ID 0 changed DCID: old seq num 0 new seq num 8\n[x TRACE quiche] c0 rx frm PING\n' >"$tmp/relinked.txt"
expect "the server's log line is read" "$(python3 -c '
import importlib.util,sys
spec=importlib.util.spec_from_file_location("e",sys.argv[1]); m=importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
print(m.peer_relinked_paths(sys.argv[2]))' "$here/../quic-interop-evidence.py" "$tmp/relinked.txt")" "[{'path': 0, 'from_seq': 0, 'to_seq': 8}]"

sed 's/"flaky": {"why"/"known-failure": {"why"/' "$tmp/moves-exp.json" >"$tmp/bad-exp.json"
python3 "$script" judge "$tmp/bad-exp.json" "$tmp/moves" >/dev/null 2>"$tmp/bad.err"
expect_rc "a pass signature on a known failure stops the gate" $? 1
expect "the misplaced pass signature is named" "$(cat "$tmp/bad.err")" "only a flaky cell takes a pass-signature"

# A FRAME_ENCODING_ERROR close counts only against a peer whose source connection id is zero-length.
cat >"$tmp/cid-exp.json" <<'EOF2'
{"our-server": {"k": {"handshake": {"known-failure": {"why": "peer: sends NEW_CONNECTION_ID with a zero-length id", "signature": {"kind": "frame-encoding-error-from-zero-length-cid-peer"}}}}}}
EOF2
mkdir "$tmp/cid"
runner "$tmp/cid/our-server__k.json" handshake:failed
cid_conn() { # <close code> <peer scid lengths json>
  printf '{"qlog":"q","local_initial_max_streams_bidi":100,"max_streams_bidi_sent":0,"peer_bidi_streams_opened":1,"remote_disable_active_migration":false,"local_closes":[{"space":"transport","code":%s}],"peer_source_cid_lengths":%s}' "$1" "$2"
}
evidence "$tmp/cid/our-server__k.evidence.json" our-server k handshake "{\"connections\":[$(cid_conn 7 '[0]')],\"exits\":{},\"migrations\":[]}"
out="$(python3 "$script" judge "$tmp/cid-exp.json" "$tmp/cid" --stale=fail)"
expect_rc "a 0x7 close against a zero-length-id peer matches" $? 0
expect "the zero-length-id match is shown" "$out" "peer's source connection id is zero-length; we closed 0x7 (FRAME_ENCODING_ERROR)"
evidence "$tmp/cid/our-server__k.evidence.json" our-server k handshake "{\"connections\":[$(cid_conn 7 '[8]')],\"exits\":{},\"migrations\":[]}"
python3 "$script" judge "$tmp/cid-exp.json" "$tmp/cid" --stale=fail >/dev/null
expect_rc "a 0x7 close against a peer with connection ids is a regression" $? 1
evidence "$tmp/cid/our-server__k.evidence.json" our-server k handshake "{\"connections\":[$(cid_conn 10 '[0]')],\"exits\":{},\"migrations\":[]}"
python3 "$script" judge "$tmp/cid-exp.json" "$tmp/cid" --stale=fail >/dev/null
expect_rc "another close code against a zero-length-id peer is a regression" $? 1

# The evidence extractor reads our endpoint's qlog and the runner's output.
extract="$here/../quic-interop-evidence.py"
d="$tmp/logs/ditchoom_x/multiplexing"
mkdir -p "$d/server/qlog"
{
  printf '{"file_schema":"urn:ietf:params:qlog:file:sequential"}\n'
  printf '{"name":"quic:parameters_set","data":{"initiator":"local","initial_max_streams_bidi":100}}\n'
  printf '{"name":"quic:parameters_set","data":{"initiator":"remote","disable_active_migration":true}}\n'
  printf '{"name":"quic:packet_received","data":{"header":{"packet_type":"initial","scil":0,"packet_number":1},"frames":[]}}\n'
  printf '{"name":"quic:packet_sent","data":{"header":{"packet_type":"initial"},"frames":[{"frame_type":"ack","acked_ranges":[[0,1],[4]]}]}}\n'
  printf '{"name":"quic:packet_received","data":{"frames":[{"frame_type":"stream","stream_id":400},{"frame_type":"stream","stream_id":401}]}}\n'
  printf '{"name":"quic:packet_sent","data":{"frames":[{"frame_type":"max_streams","stream_type":"bidirectional","maximum":90}]}}\n'
  printf '{"name":"quic:packet_sent","data":{"frames":[{"frame_type":"connection_close","error_space":"transport","error_code":4}]}}\n'
  printf '{"name":"quic:packet_sent","data":{"frames":[{"frame_type":"connection_close","error_space":"transport","error_code":4}]}}\n'
} >"$d/server/qlog/quiche-server-1.sqlog"
printf "2026-11-14 13:40:27,246 Container exits: b'client exited with code 0'\n" >"$d/output.txt"
python3 -I "$extract" "$tmp/logs" our-server x "$tmp/ev.json"
expect_rc "the extractor runs" $? 0
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["multiplexing"]; c=t["connections"][0]; print(c["local_initial_max_streams_bidi"], c["max_streams_bidi_sent"], c["peer_bidi_streams_opened"], c["local_closes"], c["remote_disable_active_migration"], t["exits"], c["peer_source_cid_lengths"])' "$tmp/ev.json")"
expect "the extractor reads limits, streams, one close per code and exits" "$ev" "100 90 101 [{'code': 4, 'space': 'transport'}] True {'client': 0} [0]"
ev="$(python3 -c 'import json,sys; c=json.load(open(sys.argv[1]))["tests"]["multiplexing"]["connections"][0]; print(c["peer_unfinished_streams"])' "$tmp/ev.json")"
expect "the extractor counts streams begun without a FIN (400 above is peer-opened, 401 is ours-to-open)" "$ev" "1"
ev="$(python3 -c 'import json,sys; c=json.load(open(sys.argv[1]))["tests"]["multiplexing"]["connections"][0]; print(c["rx_initial_unlogged"])' "$tmp/ev.json")"
expect "the extractor counts Initial packets we acknowledged that the qlog never shows arriving (0 and 4; 1 arrived)" "$ev" "2"
d2="$tmp/logs2/ditchoom_x/multiplexing"
mkdir -p "$d2/server/qlog" "$d2/client"
{
  printf '{"name":"quic:packet_received","data":{"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"fin":true},{"frame_type":"stream","stream_id":4,"offset":0},{"frame_type":"stream","stream_id":8,"offset":0},{"frame_type":"reset_stream","stream_id":8,"final_size":3}]}}\n'
  printf '{"name":"quic:packet_received","data":{"frames":[{"frame_type":"stream","stream_id":4,"offset":3,"fin":true}]}}\n'
  printf '{"name":"quic:packet_received","data":{"frames":[{"frame_type":"stream","stream_id":12,"offset":0}]}}\n'
} >"$d2/server/qlog/quiche-server-1.sqlog"
printf '[2026-11-18T22:04:46Z ERROR quiche_apps::common] connection timed out after 31.5s and only completed 3/4 requests\n' >"$d2/client/log.txt"
python3 -I "$extract" "$tmp/logs2" our-server x "$tmp/ev2.json"
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["multiplexing"]; print(t["connections"][0]["peer_unfinished_streams"], t["peer_unanswered_requests"])' "$tmp/ev2.json")"
expect "a finished, a reset and a continued stream are not unfinished; one never finished is" "$ev" "1 1"

# Which line the stock quiche client wrote on an unfinished stream comes from its own log, one request per stream in order,
# and only where every request that arrived whole is as long as its line.
d2b="$tmp/logs2b/ditchoom_quiche/multiplexing"
mkdir -p "$d2b/server/qlog" "$d2b/client"
printf '{"name":"quic:packet_received","data":{"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"fin":true,"raw":{"payload_length":8}},{"frame_type":"stream","stream_id":4,"offset":0,"raw":{"payload_length":7}},{"frame_type":"stream","stream_id":4,"offset":7,"raw":{"payload_length":1}}]}}\n' >"$d2b/server/qlog/quiche-server-1.sqlog"
unfinished_requests() {
  python3 -I "$extract" "$tmp/logs2b" our-server quiche "$tmp/ev2b.json"
  python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tests"]["multiplexing"]["connections"][0].get("peer_unfinished_requests"))' "$tmp/ev2b.json"
}
printf '[T DEBUG quiche_apps::common] sending HTTP request "GET /a\\r\\n"\n[T DEBUG quiche_apps::common] sending HTTP request "GET /bcd\\r\\n"\n' >"$d2b/client/log.txt"
expect "the extractor names the line of a cut request from the client's log" "$(unfinished_requests)" "[{'bytes': 8, 'line': 10, 'stream_id': 4}]"
printf '[T DEBUG quiche_apps::common] sending HTTP request "GET /bcd\\r\\n"\n[T DEBUG quiche_apps::common] sending HTTP request "GET /a\\r\\n"\n' >"$d2b/client/log.txt"
expect "a log whose lines do not fit the requests that arrived whole names none" "$(unfinished_requests)" "None"
printf '[T DEBUG quiche_apps::common] sending HTTP request "GET /a\\r\\n"\n' >"$d2b/client/log.txt"
expect "a log with fewer requests than streams names none" "$(unfinished_requests)" "None"

# A qlog quiche never finished writing (the process exited before the connection was freed, which is when quiche
# flushes it) is told apart: its last record is cut mid-line, or nothing was written at all.
ev="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tests"]["multiplexing"]["connections"][0]["qlog_end"])' "$tmp/ev.json")"
expect "a qlog whose last record ends whole is whole" "$ev" "whole"
d3="$tmp/logs3/x_ditchoom/transfer"
mkdir -p "$d3/client/qlog"
{
  printf '\x1e{"time":1.0,"name":"quic:packet_sent","data":{"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"fin":true}]}}\n'
  printf '\x1e{"time":3.415,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT","packet_number":3},"frames":[{"frame_type":"new_connection_id","sequence_nu'
} >"$d3/client/qlog/quiche-client-1.sqlog"
: >"$d3/client/qlog/quiche-client-2.sqlog"
python3 -I "$extract" "$tmp/logs3" our-client x "$tmp/ev3.json"
ev="$(python3 -c 'import json,sys; print(" ".join(c["qlog_end"] for c in json.load(open(sys.argv[1]))["tests"]["transfer"]["connections"]))' "$tmp/ev3.json")"
expect "a qlog cut mid-record and an empty one are truncated" "$ev" "truncated truncated"

# The handshake-family kinds: each matches the evidence that shows its failure and nothing else.
hconn() { # <qlog> <extra facts json, without braces>
  printf '{"qlog":"%s","local_initial_max_streams_bidi":100,"max_streams_bidi_sent":0,"peer_bidi_streams_opened":0,"local_closes":[],"remote_disable_active_migration":false,"rx_packets":5,"rx_initial_crypto":1,"rx_initial_acks":1,"rx_handshake_crypto":1,"rx_handshake_acks":1,"bytes_in_flight_at_end":0,"longest_wait_in_flight_ms":2000,"tx_crypto":1,"fin_sent_streams":1,"peer_resets":[]%s}' "$1" "${2:+,$2}"
}
kind_case() { # <name> <kind json> <direction> <test evidence json>
  python3 - "$script" "$2" "$3" "$4" "$1" <<'PY'
import importlib.util, json, sys
spec = importlib.util.spec_from_file_location("gate", sys.argv[1])
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)
raw = json.loads(sys.argv[2])
kind = raw.pop("kind")
result = gate.SIGNATURES[kind](raw).match(json.loads(sys.argv[4]), gate.peer_role(sys.argv[3]))
print(f"{sys.argv[5]}: {type(result).__name__}")
PY
}
check_kind() { # <name> <kind json> <direction> <evidence> <expected>
  expect "$1" "$(kind_case "$1" "$2" "$3" "$4")" "$1: $5"
}
silent='{"kind":"peer-silent-until-our-timeout","silence_s":25,"our_wait_s":8}'
check_kind "a peer silent with nothing of ours in flight" "$silent" our-client "{\"connections\":[$(hconn a '"last_rx_ms":3400,"end_ms":33400')]}" Matched
check_kind "silence while our data was in flight is not the peer's" "$silent" our-client "{\"connections\":[$(hconn a '"last_rx_ms":3400,"end_ms":33400' | sed 's/"bytes_in_flight_at_end":0/"bytes_in_flight_at_end":84/')]}" NotMatched
check_kind "silence after our own long probe wait is not the peer's" "$silent" our-client "{\"connections\":[$(hconn a '"last_rx_ms":3400,"end_ms":33400' | sed 's/"longest_wait_in_flight_ms":2000/"longest_wait_in_flight_ms":25000/')]}" NotMatched
check_kind "a short silence is not the signature" "$silent" our-client "{\"connections\":[$(hconn a '"last_rx_ms":30000,"end_ms":33400')]}" NotMatched
check_kind "a truncated qlog's last event is not the connection's end" "$silent" our-client "{\"connections\":[$(hconn a '"last_rx_ms":3400,"end_ms":33400,"qlog_end":"truncated"')]}" NotMatched
# Run 43918562845, our client against quinn, handshakeloss: the handshake completed, our request was acknowledged, and
# quinn's response never arrived; the client idled out 30 s after the one packet it heard at 24.2 s.
check_kind "a completed handshake whose response never arrived" "$silent" our-client "{\"connections\":[$(hconn a '"last_rx_ms":24193.554,"end_ms":54212.759,"tx_after_last_rx":1,"longest_wait_in_flight_ms":3964.4')]}" Matched
# The committed expectation for that cell accepts it: its signature is an any-of that includes the silent kind.
expect "quinn handshakeloss expects the silent signature as well" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["quinn"]["handshakeloss"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-never-resent-server-hello', 'peer-silent-until-our-timeout']"
hello='{"kind":"peer-never-resent-server-hello"}'
check_kind "Initial acks without a ServerHello" "$hello" our-client "{\"connections\":[$(hconn a '"close_reason":"Failed to establish connection"' | sed 's/"rx_initial_crypto":1/"rx_initial_crypto":0/')]}" Matched
check_kind "a ServerHello that arrived is not the signature" "$hello" our-client "{\"connections\":[$(hconn a '"close_reason":"Failed to establish connection"')]}" NotMatched
acked='{"kind":"peer-acked-initials-without-server-hello","min_acks":300,"min_wait_s":59}'
stuck='"rx_initial_crypto":0,"rx_handshake_crypto":0,"rx_initial_acks":2578'
check_kind "Initial acks for minutes, no ServerHello, never closed" "$acked" our-client "{\"connections\":[$(hconn a '"end_ms":270227,"last_rx_ms":270226.9' | sed "s/\"rx_initial_crypto\":1,\"rx_initial_acks\":1,\"rx_handshake_crypto\":1/$stuck/")]}" Matched
check_kind "a few Initial acks is not the signature" "$acked" our-client "{\"connections\":[$(hconn a | sed 's/"rx_initial_crypto":1,"rx_initial_acks":1,"rx_handshake_crypto":1/"rx_initial_crypto":0,"rx_handshake_crypto":0,"rx_initial_acks":3/')]}" NotMatched
check_kind "a ServerHello that arrived is not the signature" "$acked" our-client "{\"connections\":[$(hconn a | sed 's/"rx_initial_acks":1,/"rx_initial_acks":2578,/')]}" NotMatched
check_kind "a connection we closed is not the signature" "$acked" our-client "{\"connections\":[$(hconn a '"close_reason":"Failed to establish connection"' | sed "s/\"rx_initial_crypto\":1,\"rx_initial_acks\":1,\"rx_handshake_crypto\":1/$stuck/")]}" NotMatched
# Run 48104379075, our client against kwik, handshakecorruption: all 8 ServerHello Initials were lost, kwik then sent only
# acknowledgements for 60 s (610 of them), and our handshake timeout closed the connection with NO_ERROR at 60000.4 ms.
timedout='"rx_initial_crypto":0,"rx_handshake_crypto":0,"rx_initial_acks":610,"end_ms":60000.406,"last_rx_ms":59997.766'
timedout_close='"local_closes":[{"code":0,"space":"transport"}]'
t_conn() { hconn a "$timedout" | sed "s/\"rx_initial_crypto\":1,\"rx_initial_acks\":1,\"rx_handshake_crypto\":1,//;s/\"local_closes\":\[\]/$timedout_close/"; }
check_kind "Initial acks until our own handshake timeout" "$acked" our-client "{\"connections\":[$(t_conn)]}" Matched
check_kind "our close before the handshake timeout is not the signature" "$acked" our-client "{\"connections\":[$(t_conn | sed 's/"end_ms":60000.406/"end_ms":20000.4/')]}" NotMatched
check_kind "an application close of ours is not the signature" "$acked" our-client "{\"connections\":[$(t_conn | sed 's/"code":0,/"code":10,/')]}" NotMatched
check_kind "a ServerHello that arrived before our timeout is not the signature" "$acked" our-client "{\"connections\":[$(t_conn | sed 's/"rx_initial_crypto":0/"rx_initial_crypto":1/')]}" NotMatched
check_kind "too few acknowledgements before our timeout are not the signature" "$acked" our-client "{\"connections\":[$(t_conn | sed 's/"rx_initial_acks":610/"rx_initial_acks":40/')]}" NotMatched
# Run 49347207127, our client against kwik, handshakeloss: kwik's 3 ServerHello Initials were lost, it sent 497 acknowledgements
# in 60 s (the simulator delivered 693 of its 1012 datagrams) and our handshake timeout closed the connection at 60000.3 ms.
check_kind "497 Initial acks until our own handshake timeout (run 49347207127)" "$acked" our-client "{\"connections\":[$(t_conn | sed 's/"rx_initial_acks":610/"rx_initial_acks":497/;s/"end_ms":60000.406/"end_ms":60000.304/')]}" Matched
check_kind "250 acknowledgements are too few for the signature" "$acked" our-client "{\"connections\":[$(t_conn | sed 's/"rx_initial_acks":610/"rx_initial_acks":250/')]}" NotMatched
expect "kwik handshakeloss allows kwik's lost ServerHello and a lost answer to every ClientHello, not our silence" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["kwik"]["handshakeloss"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-acked-initials-without-server-hello', 'peer-packets-lost-while-we-probed-on-time']"
finished='{"kind":"peer-finished-never-arrived"}'
check_kind "Handshake acks without a Finished" "$finished" our-server "{\"connections\":[$(hconn a | sed 's/"rx_handshake_crypto":1/"rx_handshake_crypto":0/;s/"fin_sent_streams":1/"fin_sent_streams":0/')]}" Matched
check_kind "a connection we answered is not the signature" "$finished" our-server "{\"connections\":[$(hconn a | sed 's/"rx_handshake_crypto":1/"rx_handshake_crypto":0/')]}" NotMatched
reset='{"kind":"peer-reset-duplicated-request"}'
check_kind "a reset after a duplicated request" "$reset" our-client "{\"connections\":[$(hconn a | sed 's/"peer_resets":\[\]/"peer_resets":[{"stream_id":0,"final_size":0,"our_copies":3}]/')]}" Matched
check_kind "a reset of a request sent once is not the signature" "$reset" our-client "{\"connections\":[$(hconn a | sed 's/"peer_resets":\[\]/"peer_resets":[{"stream_id":0,"final_size":0,"our_copies":1}]/')]}" NotMatched
extra='{"kind":"peer-counted-extra-handshake"}'
check_kind "one handshake more than our connections" "$extra" our-client "{\"connections\":[$(hconn a),$(hconn b)],\"runner\":{\"handshakes\":{\"expected\":2,\"got\":3}}}" Matched
check_kind "an extra connection of ours is not the signature" "$extra" our-client "{\"connections\":[$(hconn a),$(hconn b),$(hconn c)],\"runner\":{\"handshakes\":{\"expected\":2,\"got\":3}}}" NotMatched
fewer='{"kind":"peer-used-fewer-connections"}'
check_kind "fewer connections than the test asks for" "$fewer" our-server "{\"connections\":[$(hconn a)],\"runner\":{\"handshakes\":{\"expected\":50,\"got\":1}}}" Matched
check_kind "as many connections as asked is not the signature" "$fewer" our-server "{\"connections\":[$(hconn a),$(hconn b)],\"runner\":{\"handshakes\":{\"expected\":2,\"got\":1}}}" NotMatched
limit='{"kind":"runner-time-limit-while-we-answered","answer_ms":5000}'
check_kind "the time limit while we answered fast" "$limit" our-server "{\"connections\":[$(hconn a '"max_answer_ms":2600')],\"runner\":{\"time_limit_s\":300}}" Matched
check_kind "a slow answer of ours is not the signature" "$limit" our-server "{\"connections\":[$(hconn a '"max_answer_ms":9000')],\"runner\":{\"time_limit_s\":300}}" NotMatched
late='{"kind":"peer-request-arrived-late","after_s":20}'
check_kind "a request long after our HANDSHAKE_DONE" "$late" our-server "{\"connections\":[$(hconn a '"handshake_done_sent_ms":11136,"first_request_ms":41802')]}" Matched
check_kind "a prompt request is not the signature" "$late" our-server "{\"connections\":[$(hconn a '"handshake_done_sent_ms":11136,"first_request_ms":11200')]}" NotMatched
lost='{"kind":"sim-lost-every-datagram-to-us","min_datagrams":5}'
check_kind "a deaf connection the simulator starved" "$lost" our-client "{\"connections\":[$(hconn a | sed 's/"rx_packets":5/"rx_packets":0/')],\"sim_to_us\":[{\"port\":57689,\"datagrams\":9,\"delivered\":0}]}" Matched
check_kind "a port that got one datagram is not the signature" "$lost" our-client "{\"connections\":[$(hconn a | sed 's/"rx_packets":5/"rx_packets":0/')],\"sim_to_us\":[{\"port\":57689,\"datagrams\":9,\"delivered\":1}]}" NotMatched
lostpeer='{"kind":"sim-lost-every-datagram-to-the-peer","min_datagrams":5}'
check_kind "a ClientHello we could not answer while every ack was lost" "$lostpeer" our-server "{\"connections\":[$(hconn a '"tx_crypto":0')],\"sim_to_peer\":[{\"port\":40390,\"datagrams\":5,\"delivered\":0}]}" Matched
check_kind "a connection that answered is not the signature" "$lostpeer" our-server "{\"connections\":[$(hconn a '"tx_crypto":2')],\"sim_to_peer\":[{\"port\":40390,\"datagrams\":5,\"delivered\":0}]}" NotMatched
empty='{"kind":"peer-left-a-download-empty"}'
check_kind "an empty download while we answered every connection" "$empty" our-server "{\"connections\":[$(hconn a),$(hconn b)],\"exits\":{\"client\":0},\"runner\":{\"empty_downloads\":1}}" Matched
check_kind "an unanswered connection is not the signature" "$empty" our-server "{\"connections\":[$(hconn a),$(hconn b | sed 's/"fin_sent_streams":1/"fin_sent_streams":0/')],\"exits\":{\"client\":0},\"runner\":{\"empty_downloads\":1}}" NotMatched
# Run 47740678716, the lsquic client against our server, handshakecorruption: one connection of 50 got only lsquic's
# first Initial, we answered it, the simulator delivered none of the 13 datagrams lsquic sent after it, and lsquic
# exited 0 with one download empty; we answered a request on every other connection.
cut='{"kind":"peer-left-a-download-empty-on-a-connection-the-sim-cut","min_lost":5}'
cutconn() { # <peer datagrams sent after its first> <delivered>
  hconn c "\"wire\":{\"peer_sent_after_last_rx\":$1,\"peer_delivered_after_last_rx\":$2,\"peer_packets_unread\":0,\"ours_sent\":4}" \
    | sed 's/"rx_packets":5/"rx_packets":1/;s/"rx_handshake_crypto":1/"rx_handshake_crypto":0/;s/"rx_handshake_acks":1/"rx_handshake_acks":0/;s/"rx_initial_acks":1/"rx_initial_acks":0/;s/"fin_sent_streams":1/"fin_sent_streams":0/;s/"tx_crypto":1/"tx_crypto":8/'
}
emptied() { # <cut connection> <empty downloads> <client exit>
  printf '{"connections":[%s,%s,%s],"exits":{"client":%s},"runner":{"empty_downloads":%s}}' "$(hconn a)" "$1" "$(hconn b)" "$3" "$2"
}
check_kind "an empty download for the one connection the simulator cut after its first Initial" "$cut" our-server "$(emptied "$(cutconn 13 0)" 1 0)" Matched
check_kind "a cut connection whose datagrams partly arrived is not the signature" "$cut" our-server "$(emptied "$(cutconn 13 1)" 1 0)" NotMatched
check_kind "fewer lost datagrams than the minimum is not the signature" "$cut" our-server "$(emptied "$(cutconn 3 0)" 1 0)" NotMatched
check_kind "more empty downloads than cut connections is not the signature" "$cut" our-server "$(emptied "$(cutconn 13 0)" 2 0)" NotMatched
check_kind "a client that exited with an error is not the signature" "$cut" our-server "$(emptied "$(cutconn 13 0)" 1 1)" NotMatched
check_kind "an empty download with no cut connection is not the signature" "$cut" our-server "$(emptied "$(hconn c)" 1 0)" NotMatched
check_kind "a ClientHello we never answered is not the signature" "$cut" our-server "$(emptied "$(cutconn 13 0 | sed 's/"tx_crypto":8/"tx_crypto":0/')" 1 0)" NotMatched
check_kind "another unanswered connection beside the cut one is not the signature" "$cut" our-server "{\"connections\":[$(cutconn 13 0),$(hconn b | sed 's/"fin_sent_streams":1/"fin_sent_streams":0/')],\"exits\":{\"client\":0},\"runner\":{\"empty_downloads\":1}}" NotMatched
expect "lsquic handshakecorruption expects the cut-connection signature as well" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-server"]["lsquic"]["handshakecorruption"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-finished-never-arrived', 'peer-left-a-download-empty', 'peer-left-a-download-empty-on-a-connection-the-sim-cut']"
# Run 46735687126, our client's active migration against nginx: five 1200-byte PATH_CHALLENGEs over 6.5 s, no
# PATH_RESPONSE, the first move Hung while nginx went on sending to the old path.
nopath='{"kind":"migration-peer-never-answered-path-challenge","min_challenges":3}'
hung='"migrations":[{"attempted":1,"succeeded":0,"first_unmoved":"Hung"}],"moves":[{"move":1,"result":"Hung","path_challenges_tx":5}]'
check_kind "probes nginx never answered, the move Hung" "$nopath" our-client-migrating "{\"connections\":[$(hconn a '"peer_closes":[],"path_challenges_tx":5,"path_responses_rx":0')],$hung}" Matched
check_kind "a PATH_RESPONSE that came back is not the signature" "$nopath" our-client-migrating "{\"connections\":[$(hconn a '"peer_closes":[],"path_challenges_tx":5,"path_responses_rx":1')],$hung}" NotMatched
check_kind "fewer probes than the minimum is not the signature" "$nopath" our-client-migrating "{\"connections\":[$(hconn a '"peer_closes":[],"path_challenges_tx":2,"path_responses_rx":0')],$hung}" NotMatched
check_kind "a move refused rather than hung is not the signature" "$nopath" our-client-migrating "{\"connections\":[$(hconn a '"peer_closes":[],"path_challenges_tx":5,"path_responses_rx":0')],\"migrations\":[{\"attempted\":1,\"succeeded\":0,\"first_unmoved\":\"PathNotValidated\"}]}" NotMatched
check_kind "a peer that closed is not the signature" "$nopath" our-client-migrating "{\"connections\":[$(hconn a '"peer_closes":[{"space":"transport","code":0}],"path_challenges_tx":5,"path_responses_rx":0')],$hung}" NotMatched
expect "nginx active-migration expects the unanswered-challenge signature or the reset after an unvalidated move" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client-migrating"]["nginx"]["active-migration"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['migration-peer-never-answered-path-challenge', 'peer-reset-path-it-never-validated']"
# Run 47392586949, our client's migrating transfer against nginx: its last move's port got 112523 bytes from nginx,
# 2.996 times the 37552 nginx received from there, then 20 stateless resets bearing the token of nginx's id 3.
unval='{"kind":"peer-reset-path-it-never-validated","min_kb":64}'
moved='{"to":"193.167.0.100:43685","first_delivered":true,"datagrams":67,"last_to":false,"peer_bytes":27634,"our_bytes":3318}'
held() { # <peer bytes> <our bytes> <last_to> <reset datagrams>
  printf '{"connections":[%s],"peer_new_destinations":[%s,{"to":"193.167.0.100:47158","first_delivered":true,"datagrams":824,"last_to":%s,"peer_bytes":%s,"our_bytes":%s}]}' \
    "$(hconn a "\"peer_stateless_resets\":{\"datagrams\":$4,\"id_seqs\":[3]}")" "$moved" "$3" "$1" "$2"
}
check_kind "a last path held at the amplification limit, then resets" "$unval" our-client-migrating "$(held 112523 37552 true 20)" Matched
check_kind "no stateless reset is not the signature" "$unval" our-client-migrating "$(held 112523 37552 true 0)" NotMatched
check_kind "a path the peer sent past the limit on was validated" "$unval" our-client-migrating "$(held 130000 37552 true 20)" NotMatched
check_kind "a path well under the limit is not one held at it" "$unval" our-client-migrating "$(held 90000 37552 true 20)" NotMatched
check_kind "too few bytes is not the signature" "$unval" our-client-migrating "$(held 3000 1000 true 20)" NotMatched
check_kind "a path the peer left is not the last one" "$unval" our-client-migrating "$(held 112523 37552 false 20)" NotMatched
expect "nginx's migrating transfer expects the reset after an unvalidated move" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client-migrating"]["nginx"]["transfer"]["flaky"]["signature"]; print(s["kind"], s["min_kb"])' "$here/../../../test-harness/quic-interop/expectations.json")" "peer-reset-path-it-never-validated 64"
# Runs 52707101044 and 52736480309, the same cell: nginx reset the connection as above, but our sixth move was Hung without a
# PATH_CHALLENGE ever sent for it (13 left, on the five ports the moves before it were carried to). That was our client's.
np="$here/fixtures/quic-interop-move-never-probed"
for run in 52707101044 52736480309; do
  check_kind "run $run: a move of ours that hung unprobed is ours" "$unval" our-client-migrating "$(cat "$np/nginx-run-$run.evidence.json")" NotMatched
done
np="$np/nginx-run-52736480309.evidence.json"
npmut() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); last=t["moves"][-1]; exec(sys.argv[2]); print(json.dumps(t))' "$np" "$1"; }
check_kind "the same run with the hung move's challenges sent and unanswered is nginx's" "$unval" our-client-migrating "$(npmut 'last["path_challenges_tx"]=3')" Matched
check_kind "a move that failed another way unprobed is ours" "$unval" our-client-migrating "$(npmut 'last["result"]="LocalPathUnavailable"')" NotMatched
check_kind "a move the peer's limits let pass owes no probe" "$unval" our-client-migrating "$(npmut 'last["result"]="NoSpareConnectionId"; del last["path_challenges_tx"]')" Matched
check_kind "a hung move whose probes the captures could not show is not proven the peer's" "$unval" our-client-migrating "$(npmut 'del last["path_challenges_tx"]')" NotMatched
check_kind "an unprobed move before one that was carried is ours too" "$unval" our-client-migrating "$(npmut 'last["result"]="Succeeded"; t["moves"][1].update(result="Hung", path_challenges_tx=0)')" NotMatched
check_kind "a hung move only the summary names is not proven the peer's" "$nopath" our-client-migrating "{\"connections\":[$(hconn a '"peer_closes":[],"path_challenges_tx":5,"path_responses_rx":0')],\"migrations\":[{\"attempted\":1,\"succeeded\":0,\"first_unmoved\":\"Hung\"}]}" NotMatched
# The rule is every signature's, whatever it looks at: each is asked on a stand-in that would match.
expect "no signature matches a run with a move of ours that hung unprobed" "$(python3 - "$script" "$np" <<'PY'
import importlib.util, json, sys
spec = importlib.util.spec_from_file_location("gate", sys.argv[1]); gate = importlib.util.module_from_spec(spec); spec.loader.exec_module(gate)
run = json.load(open(sys.argv[2]))
class Always:
    kind = "always"
    def match(self, test_evidence, peer_role): return gate.Matched("")
print(type(gate.refusing_moves_never_probed(Always)().match(run, "server")).__name__,
      [k for k, s in gate.SIGNATURES.items() if s.match.__qualname__ != "refusing_moves_never_probed.<locals>.match"])
PY
)" "NotMatched []"
expect "xquic handshakecorruption expects the empty-download signature as well" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-server"]["xquic"]["handshakecorruption"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-left-a-download-empty', 'peer-request-never-arrived', 'runner-time-limit-while-we-answered']"
# Run 49559431540: one connection of 50 lost every copy of the xquic client's request to the simulator (9 of 16 datagrams corrupted);
# our server confirmed the handshake and read 5 packets, none opening a stream, and the client exited 0 with the download empty.
expect "xquic handshakecorruption expects the lost-request connection signature" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-server"]["xquic"]["handshakecorruption"]["flaky"]["signature"]["signatures"]; print([x for x in s if x["kind"]=="peer-request-never-arrived"])' "$here/../../../test-harness/quic-interop/expectations.json")" "[{'kind': 'peer-request-never-arrived', 'min_packets': 5}]"
# Run 49559431540, our client against mvfst, handshakeloss: the simulator lost all five datagrams carrying our Finished (the first
# and four PTO re-sends) while the 1-RTT datagrams beside them arrived; mvfst had nothing in flight and sent nothing more.
expect "mvfst handshakeloss expects the probed-on-time idle-out as flaky" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["mvfst"]["handshakeloss"]["flaky"]["signature"]; print(s["kind"], s["ended_by"], s["idle_s"])' "$here/../../../test-harness/quic-interop/expectations.json")" "peer-packets-lost-while-we-probed-on-time our-idle-timeout 30"
# Run 44402991044, our-server-raised-streams against the stock quiche client: 1999 requests opened, 1992 answered, the
# other 7 began as short STREAM frames (3 bytes, no FIN: the client's send said Done) and were never finished; the
# client logged "completed 1992/1999 requests" after its idle timeout and exited 254. Each unfinished stream is a
# nonempty prefix of its request line (`GET /<file>` and a CRLF); the runner names at least one of the empty downloads.
unfin='"fin_sent_streams":1992,"peer_bidi_streams_opened":1999,"peer_unfinished_streams":7,"peer_unfinished_stream_bytes":[3,3,3,3,3,3,3]'
unf='{"kind":"peer-left-a-request-unfinished"}'
unfconn() { hconn a "$1" | sed 's/"fin_sent_streams":1,//;s/"peer_bidi_streams_opened":0,//'; }
files7='"runner":{"empty_download_files":["aa","bb","cc","dd","ee","ff","gg"]}'
check_kind "requests begun and never finished, the rest answered" "$unf" our-server "{\"connections\":[$(unfconn "$unfin")],\"exits\":{\"client\":254},\"peer_unanswered_requests\":7,$files7}" Matched
check_kind "the peer not reporting a gave-up request is not the signature" "$unf" our-server "{\"connections\":[$(unfconn "$unfin")],\"exits\":{\"client\":254},$files7}" NotMatched
check_kind "a whole request we left unanswered is not the signature" "$unf" our-server "{\"connections\":[$(unfconn "$unfin" | sed 's/"fin_sent_streams":1992/"fin_sent_streams":1991/')],\"exits\":{\"client\":254},\"peer_unanswered_requests\":7,$files7}" NotMatched
check_kind "no unfinished stream is not the signature" "$unf" our-server "{\"connections\":[$(unfconn "$unfin" | sed 's/"peer_unfinished_streams":7/"peer_unfinished_streams":0/')],\"exits\":{\"client\":254},\"peer_unanswered_requests\":7,$files7}" NotMatched
check_kind "a connection we closed is not the signature" "$unf" our-server "{\"connections\":[$(unfconn "$unfin" | sed 's/"local_closes":\[\]/"local_closes":[{"space":"transport","code":4}]/')],\"exits\":{\"client\":254},\"peer_unanswered_requests\":7,$files7}" NotMatched
# Run of 2026-12-15 (commit a6e46bc22), the stock quiche client, stream 1164: 23 of the 29 bytes of "GET /surprised-many-tractor\r\n"
# (the client's stream_send returned 23 and its HTTP/0.9 code drops the return value) and no FIN; 1998 of 1999 answered.
cut23="\"fin_sent_streams\":1998,\"peer_bidi_streams_opened\":1999,\"peer_unfinished_streams\":1,\"peer_unfinished_stream_bytes\":[23]"
check_kind "a request cut after 23 of its 29 bytes, the rest answered" "$unf" our-server "{\"connections\":[$(unfconn "$cut23")],\"exits\":{\"client\":254},\"peer_unanswered_requests\":1,\"runner\":{\"empty_download_files\":[\"surprised-many-tractor\"]}}" Matched
check_kind "an unfinished stream holding a whole request line is not a cut" "$unf" our-server "{\"connections\":[$(unfconn "$cut23" | sed 's/\[23\]/[29]/')],\"exits\":{\"client\":254},\"peer_unanswered_requests\":1,\"runner\":{\"empty_download_files\":[\"surprised-many-tractor\"]}}" NotMatched
check_kind "an unfinished stream with no bytes is not a cut" "$unf" our-server "{\"connections\":[$(unfconn "$cut23" | sed 's/\[23\]/[0]/')],\"exits\":{\"client\":254},\"peer_unanswered_requests\":1,\"runner\":{\"empty_download_files\":[\"surprised-many-tractor\"]}}" NotMatched
check_kind "an unfinished stream the runner does not report as an empty download is not a cut" "$unf" our-server "{\"connections\":[$(unfconn "$cut23")],\"exits\":{\"client\":254},\"peer_unanswered_requests\":1}" NotMatched
# Run of 2026-12-15, the same client: two requests cut, after 7 and 25 bytes; the runner stops at the first wrong download and names only that.
cut2="\"fin_sent_streams\":1997,\"peer_bidi_streams_opened\":1999,\"peer_unfinished_streams\":2,\"peer_unfinished_stream_bytes\":[7,25]"
check_kind "two requests cut, only the first empty download named" "$unf" our-server "{\"connections\":[$(unfconn "$cut2")],\"exits\":{\"client\":254},\"peer_unanswered_requests\":2,\"runner\":{\"empty_download_files\":[\"monstrous-savory-computer\"]}}" Matched
check_kind "two requests cut, one of them unexplained by the client's count" "$unf" our-server "{\"connections\":[$(unfconn "$cut2")],\"exits\":{\"client\":254},\"peer_unanswered_requests\":1,\"runner\":{\"empty_download_files\":[\"monstrous-savory-computer\"]}}" NotMatched
check_kind "two empty downloads for one unfinished stream is another failure" "$unf" our-server "{\"connections\":[$(unfconn "$cut23")],\"exits\":{\"client\":254},\"peer_unanswered_requests\":1,\"runner\":{\"empty_download_files\":[\"surprised-many-tractor\",\"another\"]}}" NotMatched
check_kind "the signature is about the peer client" "$unf" our-client "{\"connections\":[$(unfconn "$cut23")],\"exits\":{\"client\":254},\"peer_unanswered_requests\":1,\"runner\":{\"empty_download_files\":[\"surprised-many-tractor\"]}}" NotMatched
# Run 52715401652, the same client, stream 2704: 31 of the 32 bytes of "GET /spicy-frightened-notebook\r\n". Only the client's exit
# (254) was printed before the containers were taken down, so the runner compared no download; the client's log names the line.
cut31='"fin_sent_streams":1998,"peer_bidi_streams_opened":1999,"peer_unfinished_streams":1,"peer_unfinished_stream_bytes":[31]'
wrote31='"peer_unfinished_requests":[{"stream_id":2704,"bytes":31,"line":32}]'
uncompared() { printf '{"connections":[%s],"exits":%s,"peer_unanswered_requests":1,"runner":{"scenario":"simple-p2p"}}' "$(unfconn "$1")" "$2"; }
check_kind "a request cut one byte short, the downloads never compared" "$unf" our-server "$(uncompared "$cut31,$wrote31" '{"client":254}')" Matched
check_kind "the whole line without its FIN is not a cut" "$unf" our-server "$(uncompared "${cut31/\[31\]/[32]},${wrote31/:31,/:32,}" '{"client":254}')" NotMatched
check_kind "a cut whose line the client's log does not tell is not the signature" "$unf" our-server "$(uncompared "$cut31" '{"client":254}')" NotMatched
check_kind "downloads that were compared and none found empty are not the signature" "$unf" our-server "$(uncompared "$cut31,$wrote31" '{"client":254,"server":0}')" NotMatched
check_kind "a run whose output names no exit of the client is not the signature" "$unf" our-server "$(uncompared "$cut31,$wrote31" '{}')" NotMatched
check_kind "a whole request of ours unanswered beside the cut is not the signature" "$unf" our-server "$(uncompared "${cut31/1998/1997},$wrote31" '{"client":254}')" NotMatched
expect "quiche multiplexing expects the unfinished-request signature as well" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-server-raised-streams"]["quiche"]["multiplexing"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-left-a-download-empty', 'peer-left-a-request-unfinished']"
never='{"kind":"peer-request-never-arrived","min_packets":5}'
# Run 49559431540: the simulator corrupted 9 of the 16 datagrams the xquic client sent from one port; the server
# confirmed the handshake and read 5 packets, none opening a stream.
lostreq='"handshake_done_sent_ms":35,"wire":{"port":60387,"peer_sent_after_last_rx":0,"peer_delivered_after_last_rx":0,"peer_packets_unread":0}'
nostream="$(hconn a "$lostreq" | sed 's/"fin_sent_streams":1/"fin_sent_streams":0/;s/"rx_packets":5/"rx_packets":10/')"
cut60387='"sim_from_peer":[{"port":60387,"datagrams":16,"delivered":7}]'
check_kind "a confirmed connection that never got a request, the simulator losing the client's datagrams" "$never" our-server "{\"connections\":[$nostream],$cut60387}" Matched
check_kind "a connection with a request is not the signature" "$never" our-server "{\"connections\":[$(hconn a "${lostreq/\"handshake_done_sent_ms\":35,/\"handshake_done_sent_ms\":35,\"first_request_ms\":40,}" | sed 's/"fin_sent_streams":1/"fin_sent_streams":0/;s/"rx_packets":5/"rx_packets":10/')],$cut60387}" NotMatched
check_kind "nothing lost on the client's port is not the signature" "$never" our-server "{\"connections\":[$nostream],${cut60387/\"delivered\":7/\"delivered\":16}}" NotMatched
check_kind "no simulator evidence for the port is not the signature" "$never" our-server "{\"connections\":[$nostream]}" NotMatched
check_kind "a stream the peer opened and we left unanswered is not the signature" "$never" our-server "{\"connections\":[${nostream/\"peer_bidi_streams_opened\":0/\"peer_bidi_streams_opened\":1}],$cut60387}" NotMatched
check_kind "a stream the peer began and never finished is not the signature" "$never" our-server "{\"connections\":[${nostream/\"peer_bidi_streams_opened\":0/\"peer_bidi_streams_opened\":0,\"peer_unfinished_streams\":1}],$cut60387}" NotMatched
nohs='{"kind":"peer-handshake-packets-never-arrived","min_lost":5}'
stuck="$(hconn a '"close_reason":"Failed to establish connection"' | sed 's/"rx_handshake_crypto":1/"rx_handshake_crypto":0/;s/"rx_handshake_acks":1/"rx_handshake_acks":0/;s/"tx_crypto":1/"tx_crypto":19/')"
check_kind "no Handshake packet arrived while the simulator lost the client's" "$nohs" our-server "{\"connections\":[$stuck],\"sim_from_peer\":[{\"port\":34091,\"datagrams\":22,\"delivered\":12}]}" Matched
check_kind "nothing lost on the way to us is not the signature" "$nohs" our-server "{\"connections\":[$stuck],\"sim_from_peer\":[{\"port\":34091,\"datagrams\":22,\"delivered\":20}]}" NotMatched
gone='{"kind":"peer-gone-while-we-probed","min_probes":6,"silence_s":25}'
check_kind "probes unanswered for half a minute" "$gone" our-client "{\"connections\":[$(hconn a '"last_rx_ms":270,"end_ms":30286,"tx_after_last_rx":11' | sed 's/"bytes_in_flight_at_end":0/"bytes_in_flight_at_end":1144/')]}" Matched
check_kind "two unanswered packets are not the signature" "$gone" our-client "{\"connections\":[$(hconn a '"last_rx_ms":270,"end_ms":30286,"tx_after_last_rx":2' | sed 's/"bytes_in_flight_at_end":0/"bytes_in_flight_at_end":1144/')]}" NotMatched
partial='{"kind":"peer-client-hello-never-completed","min_lost":5}'
check_kind "a ClientHello that never completed" "$partial" our-server "{\"connections\":[$(hconn a | sed 's/"tx_crypto":1/"tx_crypto":0/;s/"fin_sent_streams":1/"fin_sent_streams":0/')],\"sim_from_peer\":[{\"port\":40869,\"datagrams\":9,\"delivered\":4}]}" Matched
check_kind "a ClientHello we answered is not the signature" "$partial" our-server "{\"connections\":[$(hconn a | sed 's/"fin_sent_streams":1/"fin_sent_streams":0/')],\"sim_from_peer\":[{\"port\":40869,\"datagrams\":9,\"delivered\":4}]}" NotMatched
# Run 44484652758, the stock quiche client against our server, handshakeloss: the ClientHello's first packet
# opened the connection (absent from the server's qlog), the rest never arrived, and only PINGs followed.
opening='{"kind":"peer-client-hello-only-in-its-opening-packet","min_lost":5}'
pings='s/"rx_initial_crypto":1,"rx_initial_acks":1,"rx_handshake_crypto":1,"rx_handshake_acks":1/"rx_initial_crypto":0,"rx_initial_acks":0,"rx_handshake_crypto":0,"rx_handshake_acks":0/;s/"tx_crypto":1/"tx_crypto":0/;s/"fin_sent_streams":1/"fin_sent_streams":0/'
cut38737="\"sim_from_peer\":[{\"port\":38737,\"datagrams\":9,\"delivered\":3}]"
opened="$(hconn a '"rx_initial_unlogged":1' | sed "$pings;"'s/"local_closes":\[\]/"local_closes":[{"space":"transport","code":0}]/')"
check_kind "a ClientHello only in its opening packet" "$opening" our-server "{\"connections\":[$opened],$cut38737}" Matched
check_kind "a later Initial with CRYPTO is not the signature" "$opening" our-server "{\"connections\":[${opened/\"rx_initial_crypto\":0/\"rx_initial_crypto\":1}],$cut38737}" NotMatched
check_kind "a ClientHello we answered is not the signature" "$opening" our-server "{\"connections\":[${opened/\"tx_crypto\":0/\"tx_crypto\":1}],$cut38737}" NotMatched
check_kind "a server that closed with an error is not the signature" "$opening" our-server "{\"connections\":[${opened/\"code\":0/\"code\":296}],$cut38737}" NotMatched
check_kind "an opening packet the qlog recorded is not the signature" "$opening" our-server "{\"connections\":[${opened/\"rx_initial_unlogged\":1/\"rx_initial_unlogged\":0}],$cut38737}" NotMatched
check_kind "too little loss is not the signature" "$opening" our-server "{\"connections\":[$opened],${cut38737/\"delivered\":3/\"delivered\":5}}" NotMatched
expect "quiche handshakeloss expects the opening-packet signature as well" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-server"]["quiche"]["handshakeloss"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-client-hello-never-completed', 'peer-client-hello-only-in-its-opening-packet', 'peer-client-was-closing-when-the-runner-stopped', 'peer-handshake-packets-never-arrived', 'peer-move-never-reached-us', 'peer-packets-lost-while-we-probed-on-time']"
nochallenge='{"kind":"peer-server-did-not-challenge-new-path-first"}'
check_kind "the server's first packet on a new path had no challenge" "$nochallenge" our-client "{\"connections\":[$(hconn a)],\"exits\":{\"client\":0},\"runner\":{\"server_first_packets_without_path_challenge\":2}}" Matched
check_kind "a client that failed is not the signature" "$nochallenge" our-client "{\"connections\":[$(hconn a)],\"exits\":{\"client\":1},\"runner\":{\"server_first_packets_without_path_challenge\":2}}" NotMatched
# Run 44177059008 retry, our client against the stock quiche server, handshakeloss: 59 of the ServerHello's 90 bytes
# arrived, the rest never did, and the server acknowledged 2722 of our Initial probes until the time limit.
short='{"kind":"peer-server-hello-stopped-short","min_acks":1000}'
cut='"rx_initial_crypto_end":59,"end_ms":272778.7,"last_rx_ms":272536.7'
unread='s/"rx_initial_acks":1,"rx_handshake_crypto":1,"rx_handshake_acks":1/"rx_initial_acks":2722,"rx_handshake_crypto":0,"rx_handshake_acks":0/'
check_kind "a ServerHello that stopped short, acknowledged for minutes" "$short" our-client "{\"connections\":[$(hconn a "$cut" | sed "$unread")]}" Matched
check_kind "a whole ServerHello is not the signature" "$short" our-client "{\"connections\":[$(hconn a "${cut/:59,/:90,}" | sed "$unread")]}" NotMatched
check_kind "a short ServerHello with Handshake packets read is not the signature" "$short" our-client "{\"connections\":[$(hconn a "$cut" | sed 's/"rx_initial_acks":1,/"rx_initial_acks":2722,/')]}" NotMatched
check_kind "a short ServerHello on a connection we closed is not the signature" "$short" our-client "{\"connections\":[$(hconn a "$cut,\"close_reason\":\"Failed to establish connection\"" | sed "$unread")]}" NotMatched
# Run 44177059008, the same cell: our request went out 366 ms before the server's HANDSHAKE_DONE, three copies were
# never acknowledged, and the server was silent 48 s.
early='{"kind":"peer-never-acked-early-request","min_copies":3,"silence_s":25}'
sent='"handshake_done_rx_ms":5437.4,"first_stream_tx_ms":5071.4,"max_stream_copies":3,"last_rx_ms":5437.4,"end_ms":53507.6'
inflight='s/"bytes_in_flight_at_end":0/"bytes_in_flight_at_end":642/'
check_kind "an early request never acknowledged, then silence" "$early" our-client "{\"connections\":[$(hconn a "$sent" | sed "$inflight")]}" Matched
check_kind "an acknowledged request is not the signature" "$early" our-client "{\"connections\":[$(hconn a "$sent,\"first_stream_ack_ms\":5440" | sed "$inflight")]}" NotMatched
check_kind "a request sent after HANDSHAKE_DONE is not the signature" "$early" our-client "{\"connections\":[$(hconn a "${sent/5071.4/5500}" | sed "$inflight")]}" NotMatched
check_kind "a request we never re-sent is not the signature" "$early" our-client "{\"connections\":[$(hconn a "${sent/\"max_stream_copies\":3/\"max_stream_copies\":1}" | sed "$inflight")]}" NotMatched
check_kind "a request no longer in flight is not the signature" "$early" our-client "{\"connections\":[$(hconn a "$sent")]}" NotMatched
# Run 44177059008, msquic's client against our server, amplificationlimit: 3660 bytes sent on its one 1220-byte
# datagram, four PTO expiries with nothing sent, six of its datagrams dropped.
amp='{"kind":"peer-gave-up-while-we-were-amplification-limited","min_dropped":6}'
limited="$(hconn a '"pto_expiries_after_last_tx":4' | sed 's/"rx_packets":5/"rx_packets":0/;s/"bytes_in_flight_at_end":0/"bytes_in_flight_at_end":3660/')"
check_kind "the client gave up while we were amplification-limited" "$amp" our-server "{\"connections\":[$limited],\"sim_droplist_from_peer\":6}" Matched
check_kind "a server that heard a second datagram is not the signature" "$amp" our-server "{\"connections\":[${limited/\"rx_packets\":0/\"rx_packets\":1}],\"sim_droplist_from_peer\":6}" NotMatched
check_kind "a server that sent less than its budget is not the signature" "$amp" our-server "{\"connections\":[${limited/3660/2400}],\"sim_droplist_from_peer\":6}" NotMatched
check_kind "a server that sent on its PTO is not the signature" "$amp" our-server "{\"connections\":[${limited/\"pto_expiries_after_last_tx\":4/\"pto_expiries_after_last_tx\":0}],\"sim_droplist_from_peer\":6}" NotMatched
check_kind "fewer drops than the drop list is not the signature" "$amp" our-server "{\"connections\":[$limited],\"sim_droplist_from_peer\":2}" NotMatched
expect "quiche handshakeloss expects both of its signatures" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["quiche"]["handshakeloss"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-move-never-reached-us', 'peer-never-acked-early-request', 'peer-packets-lost-while-we-probed-on-time', 'peer-server-hello-stopped-short']"
anyof='{"kind":"any-of","signatures":[{"kind":"peer-request-arrived-late","after_s":20},{"kind":"sim-lost-every-datagram-to-the-peer","min_datagrams":5}]}'
check_kind "any-of matches its second signature" "$anyof" our-server "{\"connections\":[$(hconn a '"tx_crypto":0')],\"sim_to_peer\":[{\"port\":40390,\"datagrams\":5,\"delivered\":0}]}" Matched
check_kind "any-of matches neither" "$anyof" our-server "{\"connections\":[$(hconn a)]}" NotMatched
python3 "$script" judge <(echo '{"our-client":{"p":{"handshakeloss":{"flaky":{"why":"x","signature":{"kind":"peer-silent-until-our-timeout","silence_s":25}}}}}}') "$tmp/ok" >/dev/null 2>"$tmp/bad.err"
expect_rc "a missing field stops the gate" $? 1

# The extractor reads the handshake spaces, the last packet, what was in flight, answers, resets and the runner.
d="$tmp/logs2/p_ditchoom/handshakeloss"
mkdir -p "$d/client/qlog"
{
  printf '{"time":0,"name":"quic:packet_sent","data":{"frames":[{"frame_type":"crypto"}]}}\n'
  printf '{"time":1,"name":"quic:recovery_metrics_updated","data":{"bytes_in_flight":300}}\n'
  printf '{"time":1000,"name":"quic:packet_sent","data":{"frames":[{"frame_type":"crypto"}]}}\n'
  printf '{"time":1030,"name":"quic:packet_received","data":{"header":{"packet_type":"initial"},"frames":[{"frame_type":"ack"}]}}\n'
  printf '{"time":1040,"name":"quic:packet_received","data":{"header":{"packet_type":"handshake"},"frames":[{"frame_type":"crypto"}]}}\n'
  printf '{"time":1050,"name":"quic:packet_sent","data":{"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"fin":true}]}}\n'
  printf '{"time":1060,"name":"quic:packet_sent","data":{"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"fin":true}]}}\n'
  printf '{"time":1090,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"reset_stream","stream_id":0,"final_size":0}]}}\n'
  printf '{"time":1091,"name":"quic:recovery_metrics_updated","data":{"bytes_in_flight":0}}\n'
  printf '{"time":31091,"name":"quic:connection_closed","data":{"reason":"Failed to establish connection"}}\n'
} >"$d/client/qlog/quiche-client-1.sqlog"
d3="$tmp/logs2/p_ditchoom/handshake"
mkdir -p "$d3/client/qlog"
{
  printf '{"time":10,"name":"quic:packet_received","data":{"header":{"packet_type":"initial"},"frames":[{"frame_type":"crypto","offset":27,"raw":{"payload_length":32}}]}}\n'
  printf '{"time":11,"name":"quic:packet_received","data":{"header":{"packet_type":"initial"},"frames":[{"frame_type":"crypto","offset":0,"raw":{"payload_length":27}}]}}\n'
  printf '{"time":12,"name":"quic:packet_received","data":{"header":{"packet_type":"initial"},"frames":[{"frame_type":"crypto","offset":70,"length":20}]}}\n'
  printf '{"time":20,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":9},"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"fin":true}]}}\n'
  printf '{"time":30,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"handshake_done"},{"frame_type":"ack","acked_ranges":[[3,8]]}]}}\n'
  printf '{"time":40,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"ack","acked_ranges":[[1],[9,10]]}]}}\n'
  printf '{"time":50,"name":"quic:recovery_metrics_updated","data":{"pto_count":1}}\n'
  printf '{"time":60,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":11},"frames":[{"frame_type":"ping"}]}}\n'
  printf '{"time":70,"name":"quic:recovery_metrics_updated","data":{"pto_count":1}}\n'
  printf '{"time":80,"name":"quic:recovery_metrics_updated","data":{"pto_count":2}}\n'
} >"$d3/client/qlog/quiche-client-3.sqlog"
printf "sim  | Packets: 1 Dropping packet 2 (1220 bytes) from 193.167.100.100\nsim  | Dropping packet 3 (1220 bytes) from 193.167.0.100\n" >"$d3/output.txt"
{
  printf "sim  | Corrupting 1200 bytes 193.167.100.100:443 -> 193.167.0.100:40000 offset 3 0x1 -> 0x2\n"
  printf "sim  | Forwarding 1200 bytes 193.167.100.100:443 -> 193.167.0.100:40001, corrupted 1/2\n"
  printf "First server packet on new path (('193.167.100.100', 443), ('193.167.0.224', 59022)) did not contain a PATH_CHALLENGE frame\n"
  printf "2026-11-14 15:23:49,438 Expected 50 handshakes. Got: 51\n"
} >"$d/output.txt"
python3 -I "$extract" "$tmp/logs2" our-client p "$tmp/ev2.json"
expect_rc "the extractor reads a handshake-loss test" $? 0
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["handshakeloss"]; c=t["connections"][0]; print(c["rx_initial_acks"], c["rx_initial_crypto"], c["rx_handshake_crypto"], c["last_rx_ms"], c["end_ms"], c["bytes_in_flight_at_end"], c["longest_wait_in_flight_ms"], c["peer_resets"], c["close_reason"], t["runner"], t["sim_to_us"])' "$tmp/ev2.json")"
expect "the extractor reads the handshake facts" "$ev" "1 0 1 1090.0 31091.0 0 1000.0 [{'final_size': 0, 'our_copies': 2, 'stream_id': 0}] Failed to establish connection {'handshakes': {'expected': 50, 'got': 51}, 'server_first_packets_without_path_challenge': 1} [{'datagrams': 1, 'delivered': 0, 'port': 40000}, {'datagrams': 1, 'delivered': 1, 'port': 40001}]"
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["handshake"]; c=t["connections"][0]; print(c["rx_initial_crypto_end"], c["first_stream_tx_ms"], c["handshake_done_rx_ms"], c["first_stream_ack_ms"], c["max_stream_copies"], c["pto_expiries_after_last_tx"], t["sim_droplist_from_peer"])' "$tmp/ev2.json")"
expect "the extractor reads crypto coverage, the request's timeline, PTO expiries and the drop list" "$ev" "59 20.0 30.0 40.0 1 2 1"

# The rebinding tests ask for "exactly 1 handshake"; their count is read too (run 48051550910).
printf "2026-12-08 11:57:40,267 Expected exactly 1 handshake. Got: 2\n" >>"$d/output.txt"
python3 -I "$extract" "$tmp/logs2" our-client p "$tmp/ev2b.json"
ev="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tests"]["handshakeloss"]["runner"]["handshakes"])' "$tmp/ev2b.json")"
expect "the extractor reads a rebinding test's handshake count" "$ev" "{'expected': 1, 'got': 2}"

# The handshake family judged on the one connection that failed, from real captures (2026-11-19 runs 44543141897,
# 44540058179, 44564256526 and 44546515447, each trimmed to the failing connection: our qlog, the simulator's two
# captures on its 4-tuple, the runner's lines for its port, the peer's log lines naming it). Each kind asserts what
# we did right on that connection; every negative below is a look-alike in which we did something wrong, and each
# is first shown to match the symptom alone (the naive check), so the kind is what keeps it red.
fx="$here/fixtures/quic-interop-handshake"
for cell in our-server-quinn:our-server:quinn our-server-quiche:our-server:quiche our-server-quiche-answer-lost:our-server:quiche our-server-quiche-request-lost:our-server:quiche our-server-xquic:our-server:xquic our-client-quiche:our-client:quiche our-client-quiche-anti-deadlock:our-client:quiche our-client-kwik:our-client:kwik our-client-s2n-request-lost:our-client:s2n-quic our-client-haproxy:our-client:haproxy our-client-aioquic-finished-corrupted:our-client:aioquic our-client-haproxy-finished-corrupted:our-client:haproxy our-server-lsquic-handshake-timeout:our-server:lsquic; do
  IFS=: read -r name direction peer <<<"$cell"
  python3 -I "$extract" "$fx/$name/logs" "$direction" "$peer" "$tmp/fx-$name.json"
  expect_rc "the extractor reads the $name capture" $? 0
done
conn_case() { # <name> <evidence json> <kind json> <python statements on c, the test's only connection, and test>
  python3 - "$script" "$2" "$3" "$4" "$1" <<'PY'
import importlib.util, json, sys
spec = importlib.util.spec_from_file_location("gate", sys.argv[1])
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)
evidence = json.load(open(sys.argv[2]))
test = next(iter(evidence["tests"].values()))
c = test["connections"][0]
exec(sys.argv[4])
raw = json.loads(sys.argv[3])
kind = raw.pop("kind")
result = gate.SIGNATURES[kind](raw).match(test, gate.peer_role(evidence["direction"]))
# The symptom alone: nothing more arrived until the connection ended (or the peer says it gave up), with our data
# in flight for the probing kind and none for the other.
silent = c["end_ms"] - c["last_rx_ms"] >= 30000 or test.get("peer_unanswered_requests", 0) > 0 or bool(c.get("peer_closes"))
naive = silent and (c["bytes_in_flight_before_close"] > 0) == (kind == "peer-packets-lost-while-we-probed-on-time")
print(f"{sys.argv[5]}: {type(result).__name__}, naive {'Matched' if naive else 'NotMatched'}")
PY
}
check_conn() { # <name> <evidence> <kind> <mutation> <kind result> <naive result>
  expect "$1" "$(conn_case "$1" "$2" "$3" "$4")" "$1: $5, naive $6"
}
move='{"kind":"peer-move-never-reached-us","ended_by":"our-idle-timeout","idle_s":30}'
probed='{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"our-idle-timeout","idle_s":30}'
gaveup='{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"peer-gave-up"}'
quinn="$tmp/fx-our-server-quinn.json"
haproxy="$tmp/fx-our-client-haproxy.json"
qclient="$tmp/fx-our-client-quiche.json"
qserver="$tmp/fx-our-server-quiche.json"
# Negatives first: each matches the symptom, and must not match the kind.
check_conn "a client that went quiet before any Handshake ACK (its anti-deadlock duty, RFC 9002 §6.2.2.1)" "$haproxy" "$move" 'c["rx_handshake_acks"] = 0' NotMatched Matched
check_conn "a datagram of the peer's that reached us unchanged after our last receipt" "$quinn" "$move" 'c["wire"]["peer_delivered_after_last_rx"] = 1' NotMatched Matched
check_conn "a packet of the peer's that reached us and was never read" "$haproxy" "$move" 'c["wire"]["peer_packets_unread"] = 1' NotMatched Matched
check_conn "a connection our server closed itself instead of idling out" "$quinn" "$move" 'c["local_closes"] = [{"space": "transport", "code": 0}]' NotMatched Matched
check_conn "a truncated qlog shows no close, which proves none was sent" "$quinn" "$move" 'c["qlog_end"] = "truncated"' NotMatched Matched
check_conn "a sibling connection whose request arrived and was answered" "$quinn" "$move" 'c["first_request_ms"] = 3300.0; c["fin_sent_streams"] = 1' NotMatched Matched
check_conn "a connection the captures do not tie to its 4-tuple" "$quinn" "$move" 'del c["wire"]' NotMatched Matched
check_conn "data of ours still in flight is not the peer's move" "$quinn" "$move" 'c["bytes_in_flight_at_end"] = c["bytes_in_flight_before_close"] = 1200' NotMatched NotMatched
check_conn "a probe that left out a space with unacknowledged data" "$qclient" "$probed" 'c["probes_missing_a_space"] = 1' NotMatched Matched
check_conn "a probe later than its PTO, doubled per expiry" "$qclient" "$probed" 'c["late_probes"] = 1' NotMatched Matched
check_conn "a packet of the peer's that reached us while we probed and was never read" "$qclient" "$probed" 'c["wire"]["peer_packets_unread"] = 1' NotMatched Matched
check_conn "a peer report that names another connection" "$qserver" "$gaveup" 'c["peer_gave_up_requests"] = 0; test["peer_unanswered_requests"] = 1' NotMatched Matched
check_conn "a request that reached our server whole and got no answer" "$qserver" "$gaveup" 'c["first_request_ms"] = 16600.0; c["peer_bidi_streams_opened"] = 1' NotMatched Matched
check_conn "a peer that closed with an error code, a complaint about us" "$fx/our-client-nginx.evidence.json" '{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"peer-closed"}' 'c["peer_closes"] = [{"space": "transport", "code": 10}]' NotMatched Matched
# The real failures match.
check_conn "quinn's request, dropped once and never sent again in 30 s (run 44543141897)" "$quinn" "$move" '' Matched Matched
check_conn "haproxy's Handshake flight corrupted until our idle timeout (run 44546515447)" "$haproxy" "$move" '' Matched Matched
check_conn "the stock quiche server's HANDSHAKE_DONE lost while we probed on time (run 44564256526)" "$qclient" "$probed" '' Matched Matched
check_conn "the stock quiche client's request lost five times, the client gave up on this connection (run 44540058179)" "$qserver" "$gaveup" '' Matched Matched
# Run 44685812497: our answer lost three times; its probes waited the PTO of the RTT estimate when each fired (1.3 s
# smoothed after later samples), not of the estimate when the answer went out (1.9 s), so neither is late.
check_conn "the stock quiche client gave up while our answer was lost on every PTO (run 44685812497)" "$tmp/fx-our-server-quiche-answer-lost.json" "$gaveup" 'assert c["late_probes"] == 0 and c["fin_sent_streams"] == 1' Matched Matched
check_conn "the stock quiche client's request lost twice, then only its acknowledgements for 30 s (run 44683082845)" "$tmp/fx-our-server-quiche-request-lost.json" "$move" '' Matched Matched
# Run 44690803861: our probes judged from the timer as RFC 9002 arms it. kwik: a probe 2 ms after a receipt is the
# expiry quiche logged, and before confirmation only Handshake sends arm the timer. Stock quiche: with nothing in
# flight and no Handshake ACK yet, the anti-deadlock timer runs from our last receipt (§6.2.2.1).
check_conn "the xquic client's request lost three times, then nothing for 30 s and an exit 0 (run 44700038452)" "$tmp/fx-our-server-xquic.json" "$move" '' Matched Matched
# Run 49399063796: every datagram that carried our Finished (five, on PTOs of 1, 2, 4, 8 and 16 s) was lost by the simulator;
# the xquic server, with nothing of its own in flight, buffered our 1-RTT request unacknowledged and stayed silent to our idle timeout.
xq="$fx/our-client-xquic.evidence.json"
check_conn "xquic's server silent after every copy of our Finished was lost, our probes on time (run 49399063796)" "$xq" "$probed" '' Matched Matched
check_conn "the same connection with a probe that left out a space with unacknowledged data" "$xq" "$probed" 'c["probes_missing_a_space"] = 1' NotMatched Matched
check_conn "the same connection with a probe later than its PTO" "$xq" "$probed" 'c["late_probes"] = 1' NotMatched Matched
expect "xquic handshakeloss expects its inflated PTO as well as our lost Finished" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["xquic"]["handshakeloss"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-packets-lost-while-we-probed-on-time', 'peer-silent-until-our-timeout']"
# Run 46885923950: the simulator lost 5 of one lsquic connection's 7 Initials and all 6 of our answers before its 10 s
# handshake timer expired; lsquic dropped that file and exited 0. Our probes after the second ClientHello copy keep
# the backoff its receipt (no ACK) did not reset (RFC 9002 §6.2.1, A.6), so they are on time.
lsq="$tmp/fx-our-server-lsquic-handshake-timeout.json"
unheard='{"kind":"peer-handshake-timed-out-hearing-nothing","min_sent":5}'
lsq_case() { # <name> <python statements on c, the test's only connection, and test> <expected>
  expect "$1" "$(python3 - "$script" "$lsq" "$unheard" "$2" "$1" <<'PY'
import importlib.util, json, sys
spec = importlib.util.spec_from_file_location("gate", sys.argv[1])
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)
evidence = json.load(open(sys.argv[2]))
test = evidence["tests"]["handshakeloss"]
c = test["connections"][0]
exec(sys.argv[4])
raw = json.loads(sys.argv[3])
kind = raw.pop("kind")
print(f"{sys.argv[5]}: {type(gate.SIGNATURES[kind](raw).match(test, gate.peer_role(evidence['direction']))).__name__}")
PY
)" "$1: $3"
}
lsq_case "lsquic's handshake timer expired on a connection none of our 9 datagrams reached in time (run 46885923950)" 'assert c["late_probes"] == 0 and c["peer_handshake_timeouts"] == [{"received": 0}] and c["wire"]["ours_sent"] == 9 and test["runner"]["missing_downloads"] == 1' Matched
lsq_case "a connection on which the peer heard a packet of ours is not the signature" 'c["peer_handshake_timeouts"] = [{"received": 1}]' NotMatched
lsq_case "a connection the peer's log names no handshake timeout on is not the signature" 'c["peer_handshake_timeouts"] = []' NotMatched
lsq_case "a probe of ours later than its PTO, doubled per expiry, is not the signature" 'c["late_probes"] = 1' NotMatched
lsq_case "a probe that left out a space is not the signature" 'c["probes_missing_a_space"] = 1' NotMatched
lsq_case "a ClientHello we never answered is not the signature" 'c["tx_crypto"] = 0' NotMatched
lsq_case "a packet of the peer's that reached us unread is not the signature" 'c["wire"]["peer_packets_unread"] = 1' NotMatched
lsq_case "fewer datagrams of ours than min_sent is not the signature" 'c["wire"]["ours_sent"] = 4' NotMatched
lsq_case "a connection whose request arrived is not the signature" 'c["first_request_ms"] = 3000.0' NotMatched
lsq_case "more files missing than connections the peer never heard is not the signature" 'test["runner"]["missing_downloads"] = 2' NotMatched
lsq_case "a client that exited with an error is not the signature" 'test["exits"]["client"] = 1' NotMatched
# The receipt with an ACK resets the backoff: the same probes are then late.
rm -rf "$tmp/lsq-ack" && cp -R "$fx/our-server-lsquic-handshake-timeout" "$tmp/lsq-ack"
python3 - "$(find "$tmp/lsq-ack" -name '*.sqlog')" <<'PY'
import sys
path = sys.argv[1]
text = open(path).read()
receipt = '"packet_number":4,'
at = text.index(receipt)
frames = text.index('"frames":[', at) + len('"frames":[')
open(path, "w").write(text[:frames] + '{"frame_type":"ack","acked_ranges":[[0,0]]},' + text[frames:])
PY
python3 -I "$extract" "$tmp/lsq-ack/logs" our-server lsquic "$tmp/lsq-ack.json"
expect "a receipt carrying an ACK resets the backoff, so the same probes are late" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tests"]["handshakeloss"]["connections"][0]["late_probes"])' "$tmp/lsq-ack.json")" "2"
# The checked-in lsquic handshakeloss entry keeps that failure green, and a look-alike our probes caused red.
python3 - "$here/../../../test-harness/quic-interop/expectations.json" "$tmp/lsq-exp.json" <<'PY'
import json, sys
entry = json.load(open(sys.argv[1]))["our-server"]["lsquic"]["handshakeloss"]
json.dump({"our-server": {"lsquic": {"handshakeloss": entry}}}, open(sys.argv[2], "w"))
PY
mkdir "$tmp/lsq"
runner "$tmp/lsq/our-server__lsquic.json" handshakeloss:failed
cp "$lsq" "$tmp/lsq/our-server__lsquic.evidence.json"
out="$(python3 "$script" judge "$tmp/lsq-exp.json" "$tmp/lsq" --stale=fail)"
expect_rc "the checked-in lsquic handshakeloss entry keeps the handshake timeout green" $? 0
expect "the handshake timeout is shown as a proven flaky" "$out" "| flaky (signature) | our-server | lsquic | handshakeloss | failed | flaky |"
cp "$tmp/lsq-ack.json" "$tmp/lsq/our-server__lsquic.evidence.json"
python3 "$script" judge "$tmp/lsq-exp.json" "$tmp/lsq" --stale=fail >/dev/null
expect_rc "the same failure with late probes of ours fails the gate" $? 1
# Run 44694699576 (#912), s2n-quic against our server, both attempts (their captures are 0.9 MB each: s2n reuses one
# port for every connection; the extracted evidence is the fixture).
check_conn "s2n-quic's request lost, its probes only its Finished, our HANDSHAKE_DONE lost three times" "$fx/our-server-s2n-confirmation-lost.evidence.json" "$probed" '' Matched Matched
check_conn "s2n-quic's request lost twice, then only PINGs until it gave up on this connection" "$fx/our-server-s2n-request-lost.evidence.json" '{"kind":"peer-move-never-reached-us","ended_by":"peer-gave-up"}' '' Matched Matched
check_conn "a connection we closed with an error is not one the peer gave up on" "$fx/our-server-s2n-request-lost.evidence.json" '{"kind":"peer-move-never-reached-us","ended_by":"peer-gave-up"}' 'c["local_closes"] = [{"space": "transport", "code": 10}]' NotMatched Matched
check_conn "data of ours in flight before our close is not the peer's move" "$fx/our-server-s2n-request-lost.evidence.json" '{"kind":"peer-move-never-reached-us","ended_by":"peer-gave-up"}' 'c["bytes_in_flight_before_close"] = 1200' NotMatched NotMatched
# Run 48623658461: the handshake took 4.1 s, so our first RTT sample was 3.1 s and our PTO 10.6 s; the answer, both PTO
# copies and the client's acknowledgement of our last packet were lost, the s2n-quic client gave up at 30 s and the
# runner stopped our server (a close with code 0) before our own idle timeout, which RFC 9000 §10.1 holds past 3 PTOs.
check_conn "s2n-quic gave up on a connection whose answer was lost on every probe of ours (run 48623658461)" "$fx/our-server-s2n-response-lost-server-stopped.evidence.json" "$gaveup" '' Matched Matched
check_conn "the same connection closed with an error of ours is not the peer giving up" "$fx/our-server-s2n-response-lost-server-stopped.evidence.json" "$gaveup" 'c["local_closes"] = [{"space": "transport", "code": 10}]' NotMatched Matched
check_conn "the same connection with a probe of ours held back a doubling" "$fx/our-server-s2n-response-lost-server-stopped.evidence.json" "$gaveup" 'c["late_probes"] = 1' NotMatched Matched
check_conn "the same connection with the peer's packet reaching us" "$fx/our-server-s2n-response-lost-server-stopped.evidence.json" "$gaveup" 'c["wire"]["peer_delivered_after_last_rx"] = 1' NotMatched Matched
# Run 44712666803 (#991): every copy of our request to s2n-quic and every acknowledgement it sent back were lost.
check_conn "our request to s2n-quic lost on all five PTO copies (run 44712666803)" "$tmp/fx-our-client-s2n-request-lost.json" "$probed" '' Matched Matched
check_conn "the same connection with our request held back a doubling" "$tmp/fx-our-client-s2n-request-lost.json" "$probed" 'c["late_probes"] = 1' NotMatched Matched
# Run 46684214820, our client against kwik, rebind-port: the core paces a probe's packets (RFC 9002 §7.7), so at a
# long smoothed RTT the Handshake and 1-RTT packets answering one expiry leave about 3 ms apart. They are one burst.
paced_probe() { # <ms between the probe's packets>
  python3 - "$extract" "$1" <<'PY'
import importlib.util, sys
spec = importlib.util.spec_from_file_location("evidence", sys.argv[1])
ev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ev)
gap = float(sys.argv[2])
def sent(t, space, pn, frames): return {"time": t, "name": "quic:packet_sent", "data": {"header": {"packet_type": space, "packet_number": pn}, "frames": frames}}
crypto = [{"frame_type": "crypto", "offset": 0, "length": 36}]
stream = [{"frame_type": "stream", "stream_id": 0, "offset": 0, "length": 20, "fin": True}]
records = [
    sent(100.0, "initial", 0, [{"frame_type": "crypto", "offset": 0, "length": 250}]),
    {"time": 200.0, "name": "quic:packet_received", "data": {"header": {"packet_type": "initial", "packet_number": 0}, "frames": [{"frame_type": "ack", "acked_ranges": [[0, 0]]}]}},
    sent(201.0, "handshake", 2, crypto),
    sent(201.5, "1RTT", 4, stream),
    {"time": 1200.0, "name": "quic:recovery_metrics_updated", "data": {"pto_count": 1}},
    sent(1200.5, "handshake", 5, crypto),
    sent(1200.5 + gap, "handshake", 6, crypto),
    sent(1200.5 + 2 * gap, "1RTT", 7, stream),
]
print(ev.probe_facts(records, "client")[0])
PY
}
expect "a probe paced 3 ms apart carries every space" "$(paced_probe 3)" "0"
expect "two sends 20 ms apart are two bursts, the first without the 1-RTT data" "$(paced_probe 20)" "1"
# Run 47686142295, our client against kwik, handshakeloss: kwik's five ServerHellos were all lost and it never re-sent one,
# while its ACKs of our Initial probes kept our idle timer from firing for 265 s. Our client, never sure kwik validated
# its address, keeps its backoff (RFC 9002 §6.2.1): 3599 expiries, a wait past a double's range, and the extractor
# raised OverflowError, which left every cell of that peer without evidence.
unbounded_backoff() {
  python3 - "$extract" <<'PY'
import importlib.util, sys
spec = importlib.util.spec_from_file_location("evidence", sys.argv[1])
ev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ev)
records = [{"time": 0.9, "name": "quic:packet_sent", "data": {"header": {"packet_type": "initial", "packet_number": 0}, "frames": [{"frame_type": "crypto", "offset": 0, "length": 250}]}}]
for i in range(1100):
    t = 1000.0 + 50.0 * i
    records.append({"time": t, "name": "quic:recovery_metrics_updated", "data": {"pto_count": 1, "bytes_in_flight": 1200}})
    records.append({"time": t + 1, "name": "quic:packet_sent", "data": {"header": {"packet_type": "initial", "packet_number": i + 1}, "frames": [{"frame_type": "ping"}, {"frame_type": "padding"}]}})
    records.append({"time": t + 30, "name": "quic:packet_received", "data": {"header": {"packet_type": "initial", "packet_number": i}, "frames": [{"frame_type": "ack", "acked_ranges": [[i + 1, i + 1]]}, {"frame_type": "padding"}]}})
    records.append({"time": t + 30, "name": "quic:recovery_metrics_updated", "data": {"pto_count": 0, "bytes_in_flight": 1200}})
records.append({"time": 1000.0 + 50.0 * 1100, "name": "quic:recovery_metrics_updated", "data": {"pto_count": 1, "bytes_in_flight": 1200}})
print(ev.probe_facts(records, "client"))
PY
}
expect "a backoff of 1100 expiries is a wait no probe of ours is late for, not an OverflowError" "$(unbounded_backoff 2>&1)" "(0, 0)"
# Run 44695470583's nginx connection ran 61 s (4 MB of captures); its extracted evidence is the fixture.
check_conn "nginx's ServerHello in 6 of 400 probes, all corrupted, then its NO_ERROR close (run 44695470583)" "$fx/our-client-nginx.evidence.json" '{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"peer-closed"}' 'assert c["late_probes"] == 0 and c["wire"]["peer_packets_unread"] == 0' Matched Matched
check_conn "kwik never sending HANDSHAKE_DONE nor its lost answer while we re-sent our Finished on time (run 44690803861)" "$tmp/fx-our-client-kwik.json" "$probed" 'assert c["late_probes"] == 0, c["late_probes"]' Matched Matched
check_conn "the stock quiche server's Handshake flight unread before its ServerHello, our anti-deadlock PINGs on time (run 44690803861)" "$tmp/fx-our-client-quiche-anti-deadlock.json" "$probed" 'assert c["late_probes"] == 0, c["late_probes"]' Matched Matched
for e in "$quinn" "$haproxy" "$qclient" "$qserver"; do
  ev="$(python3 -c 'import json,sys; c=next(iter(json.load(open(sys.argv[1]))["tests"].values()))["connections"][0]; print(c["probes_missing_a_space"], c["late_probes"], c["wire"]["peer_packets_unread"], c["wire"]["peer_delivered_after_last_rx"])' "$e")"
  expect "on time, every space, every packet read: $(basename "$e")" "$ev" "0 0 0 0"
done
expect "the stock quiche client's report is tied to its port" "$(python3 -c 'import json,sys; c=next(iter(json.load(open(sys.argv[1]))["tests"].values()))["connections"][0]; print(c["wire"]["port"], c["peer_gave_up_requests"])' "$qserver")" "49436 1"
# The same bugs from the raw captures: our qlog edited as a buggy endpoint would have written it.
mutated() { # <fixture> <direction> <peer> <python statements on lines, the qlog's records> <out evidence>
  rm -rf "$tmp/mut" && cp -R "$fx/$1" "$tmp/mut"
  local q
  q="$(find "$tmp/mut" -name '*.sqlog')"
  python3 - "$q" "$4" <<'PY'
import json, sys
path = sys.argv[1]
head, *lines = open(path).read().splitlines()
lines = [json.loads(l.lstrip("\x1e")) for l in lines if l.strip()]
exec(sys.argv[2])
open(path, "w").write("\n".join([head] + [json.dumps(l) for l in lines]) + "\n")
PY
  python3 -I "$extract" "$tmp/mut/logs" "$2" "$3" "$5"
}
# haproxy's Initial ACK at 7.04 s reached us unchanged, before two it sent later that we read; a qlog without it is an
# endpoint that dropped it.
mutated our-client-haproxy our-client haproxy 'lines = [l for l in lines if not (l.get("name") == "quic:packet_received" and l["data"]["header"].get("packet_number") == 7)]' "$tmp/mut-unread.json"
check_conn "the extractor sees a packet that reached us unread" "$tmp/mut-unread.json" "$move" 'assert c["wire"]["peer_packets_unread"] == 1, c["wire"]' NotMatched Matched
# Our probe at 150.97 s carried our Finished and our request; without the request it covers one space only.
mutated our-client-quiche our-client quiche 'lines = [l for l in lines if not (l.get("name") == "quic:packet_sent" and l["data"]["header"].get("packet_number") == 22)]' "$tmp/mut-space.json"
check_conn "the extractor sees a probe that left the request out" "$tmp/mut-space.json" "$probed" 'assert c["probes_missing_a_space"] == 1, c["probes_missing_a_space"]' NotMatched Matched
# The same probe one doubling later: a backoff that was never reset.
mutated our-client-quiche our-client quiche 'lines = [dict(l, time=l["time"] + 11950) if 150900 < l.get("time", 0) < 151000 else l for l in lines]' "$tmp/mut-late.json"
check_conn "the extractor sees a probe a doubling late" "$tmp/mut-late.json" "$probed" 'assert c["late_probes"] == 1, c["late_probes"]' NotMatched Matched
# No probe at all after our last receipt, with our Finished and request unacknowledged.
mutated our-client-quiche our-client quiche 'lines = [l for l in lines if not (l.get("name") == "quic:packet_sent" and l["time"] > 139100)]' "$tmp/mut-silent.json"
check_conn "the extractor sees a timer that never fired" "$tmp/mut-silent.json" "$probed" 'assert c["late_probes"] == 1, c["late_probes"]' NotMatched Matched
# A peer report that names no port is tied to connections by elimination: as many of our server's connections never
# received a request as the peer says it gave up on.
python3 - "$extract" <<'PY' >"$tmp/elim.out"
import importlib.util, sys
spec = importlib.util.spec_from_file_location("ev", sys.argv[1])
ev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ev)
def conns():
    return [{"qlog": "a", "wire": {}, "first_request_ms": 1.0, "peer_gave_up_requests": 0}, {"qlog": "b", "wire": {}, "peer_gave_up_requests": 0}]
one = conns(); ev.attribute_by_elimination(one, "server", {}, 1)
two = conns(); ev.attribute_by_elimination(two, "server", {}, 2)
named = conns(); ev.attribute_by_elimination(named, "server", {40000: 1}, 1)
print([c["peer_gave_up_requests"] for c in one], [c["peer_gave_up_requests"] for c in two], [c["peer_gave_up_requests"] for c in named])
PY
expect "elimination ties the report to the one connection without a request, and only then" "$(cat "$tmp/elim.out")" "[0, 1] [0, 0] [0, 0]"
# Run 53191741947: two connections never received a request when the s2n-quic client ended at its first failure. Its own log names the one it gave up on.
printf '%b\n' "$(cat <<'LOG'
  1.1s s2n_quic:client:conn: recovery_metrics: path=Path { local_cid: 0x01, remote_addr: 193.167.100.100:443, remote_cid: 0xbb, id: 0 } min_rtt=1s \033[3mid\033[0m\033[2m=\033[0m37
  1.2s s2n_quic:client:conn: recovery_metrics: path=Path { local_cid: 0x02, remote_addr: 193.167.100.100:443, remote_cid: 0xcc, id: 0 } min_rtt=1s \033[3mid\033[0m\033[2m=\033[0m45
  2.0s s2n_quic:client:conn: connection_closed: error=Closed { initiator: Local } \033[3mid\033[0m\033[2m=\033[0m44
  35.4s s2n_quic:client:conn: connection_closed: error=IdleTimerExpired { source: Location { line: 1251 } } \033[3mid\033[0m\033[2m=\033[0m37
LOG
)" >"$tmp/s2n-logs.txt"
python3 - "$extract" "$tmp/s2n-logs.txt" <<'PY' >"$tmp/s2n-id.out"
import importlib.util, sys
spec = importlib.util.spec_from_file_location("ev", sys.argv[1])
ev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ev)
conns = [{"qlog": q, "wire": {"scid": q}, "peer_gave_up_requests": 0} for q in ("aa", "bb", "cc")]
answered = [{"qlog": "bb", "wire": {"scid": "bb"}, "first_request_ms": 1.0, "peer_gave_up_requests": 0}]
ids = ev.s2n_idled_out_ids(sys.argv[2])
ev.attribute_by_connection_id(conns, ids); ev.attribute_by_connection_id(answered, ids)
print([c["peer_gave_up_requests"] for c in conns], [c["peer_gave_up_requests"] for c in answered], sorted(ev.s2n_idled_out_ids("/nonexistent")))
PY
expect "the s2n-quic client's log names the connection it idled out on, not its stuck sibling" "$(cat "$tmp/s2n-id.out")" "[0, 1, 0] [0] []"
# Run 44717833402: every Initial of one quinn connection was lost, so our server never began that connection.
fromlost='{"kind":"sim-lost-every-datagram-from-the-peer","min_datagrams":5}'
wired="$(hconn a '"wire":{"port":33276,"peer_sent_after_last_rx":0,"peer_delivered_after_last_rx":0,"peer_packets_unread":0}')"
check_kind "a peer port whose every datagram was lost, with no connection of ours there" "$fromlost" our-server "{\"connections\":[$wired],\"sim_from_peer\":[{\"port\":41604,\"datagrams\":8,\"delivered\":0},{\"port\":33276,\"datagrams\":9,\"delivered\":6}]}" Matched
check_kind "a datagram from that port that reached us, and no connection of ours (we dropped it), is not the signature" "$fromlost" our-server "{\"connections\":[$wired],\"sim_from_peer\":[{\"port\":41604,\"datagrams\":8,\"delivered\":1}]}" NotMatched
check_kind "a port a connection of ours is tied to is not the signature" "$fromlost" our-server "{\"connections\":[$wired],\"sim_from_peer\":[{\"port\":33276,\"datagrams\":8,\"delivered\":0}]}" NotMatched
# The idled-out kind judges the lost datagrams on the probing connection's own port, not on any port of the test.
idled='{"kind":"peer-idled-out-while-we-probed","min_probes":3,"min_lost":5}'
probing="$(hconn a '"tx_after_last_rx":15,"wire":{"port":39352,"peer_sent_after_last_rx":0,"peer_delivered_after_last_rx":0,"peer_packets_unread":0}')"
check_kind "our probes lost on the probing connection's port (run 43947308066)" "$idled" our-server "{\"connections\":[$probing],\"peer_unanswered_requests\":1,\"sim_to_peer\":[{\"port\":39352,\"datagrams\":9,\"delivered\":2}]}" Matched
check_kind "datagrams lost on another connection's port are not the signature" "$idled" our-server "{\"connections\":[$probing],\"peer_unanswered_requests\":1,\"sim_to_peer\":[{\"port\":40001,\"datagrams\":9,\"delivered\":2}]}" NotMatched
check_kind "a probing connection the captures do not tie to a port is not the signature" "$idled" our-server "{\"connections\":[$(hconn a '"tx_after_last_rx":15')],\"peer_unanswered_requests\":1,\"sim_to_peer\":[{\"port\":39352,\"datagrams\":9,\"delivered\":2}]}" NotMatched
# xquic's response, sent three times on its inflated PTO and lost each time: our request was acknowledged and our
# client holds HANDSHAKE_DONE, so the next move is the peer's (two real connections, trimmed to the failing one).
xa="$fx/our-client-xquic-response-lost-a.evidence.json"
xb="$fx/our-client-xquic-response-lost-b.evidence.json"
xf="$fx/our-client-xquic-finished-lost.evidence.json"
xt="$fx/our-client-xquic-two-attempts.evidence.json"
check_conn "xquic's response lost on all three of its PTO sends, our request acknowledged (run 45038591312)" "$xa" "$move" 'assert c["bytes_in_flight_before_close"] == 0 and "handshake_done_rx_ms" in c and c["our_streams_unfinished"] == 1 and c["wire"]["peer_delivered_after_last_rx"] == 0 and c["wire"]["peer_packets_unread"] == 0' Matched Matched
check_conn "xquic's response lost again on a connection of the same shape (run 45037712761)" "$xb" "$move" 'assert c["bytes_in_flight_before_close"] == 0 and "handshake_done_rx_ms" in c' Matched Matched
check_conn "the same connection with data of ours still in flight before our close" "$xa" "$move" 'c["bytes_in_flight_at_end"] = c["bytes_in_flight_before_close"] = 1200' NotMatched NotMatched
check_conn "the same connection with a datagram of the peer's that reached us after our last receipt" "$xa" "$move" 'c["wire"]["peer_delivered_after_last_rx"] = 1' NotMatched Matched
check_conn "the same connection with a packet of the peer's that reached us and was never read" "$xb" "$move" 'c["wire"]["peer_packets_unread"] = 1' NotMatched Matched
check_conn "the same connection before HANDSHAKE_DONE and any Handshake ACK reached us" "$xa" "$move" 'del c["handshake_done_rx_ms"]; c["rx_handshake_acks"] = 0' NotMatched Matched
check_conn "the same connection closed by us instead of idling out" "$xa" "$move" 'c["local_closes"] = [{"space": "transport", "code": 0}]' NotMatched Matched
check_conn "the same connection ended before our idle timeout" "$xa" "$move" 'c["end_ms"] = c["last_rx_ms"] + 29000' NotMatched NotMatched
check_conn "the same connection whose response arrived whole" "$xa" "$move" 'c["our_streams_unfinished"] = 0' NotMatched Matched
# Its second attempt: all eight copies of our Finished lost while our 1-RTT datagrams arrived, our probes on time.
check_conn "the Finished of ours lost on every copy while our probes ran on time (run 45038591312, attempt 2)" "$xf" "$probed" 'assert c["bytes_in_flight_before_close"] > 0 and c["probes_missing_a_space"] == 0 and c["late_probes"] == 0' Matched Matched
check_conn "that connection is not one where the peer's move was missing: our data was in flight" "$xf" "$move" '' NotMatched NotMatched
check_conn "that connection with a probe that left a space out" "$xf" "$probed" 'c["probes_missing_a_space"] = 1' NotMatched Matched
# Run 49422321311, our client against kwik, handshakecorruption: five datagrams of ours carrying our Finished were
# corrupted in a row, so our probes backed off 0.8, 1.6, 3.3, 6.5 and 13.1 s (RFC 9002 s6.2.1) and the handshake finished
# at 25.6 s; kwik's response, sent on the sixth, was lost too and its next send came 28 s later, after our idle timeout.
kw="$fx/our-client-kwik-finished-lost-five-times.evidence.json"
silent14='{"kind":"peer-silent-until-our-timeout","silence_s":25,"our_wait_s":14}'
check_conn "kwik silent after our Finished was lost five times, our probes doubling to 13.1 s (run 49422321311)" "$kw" "$silent14" 'assert c["bytes_in_flight_at_end"] == 0 and c["longest_wait_in_flight_ms"] > 13000' Matched Matched
check_conn "the same connection under the 8 s bound the other kwik shape needs" "$kw" "$silent" '' NotMatched Matched
check_conn "the same connection with a wait past the next doubling (ours late)" "$kw" "$silent14" 'c["longest_wait_in_flight_ms"] = 26200' NotMatched Matched
check_conn "the same connection with data of ours in flight at the end" "$kw" "$silent14" 'c["bytes_in_flight_at_end"] = 63' NotMatched Matched
check_conn "the same connection ended before 25 s of the peer's silence" "$kw" "$silent14" 'c["end_ms"] = c["last_rx_ms"] + 24000' NotMatched NotMatched
expect "kwik handshakecorruption expects the silent signature up to our fifth doubling" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["kwik"]["handshakecorruption"]["flaky"]["signature"]["signatures"][0]; print(s["kind"], s["our_wait_s"])' "$here/../../../test-harness/quic-interop/expectations.json")" "peer-silent-until-our-timeout 14"
# Run 48533412200, our client against xquic, handshakecorruption: xquic acknowledged our ClientHello and sent its flight
# four times (0, 0.75, 3.75, 15.75 s; seven 1162-byte datagrams); the simulator delivered none of them, xquic's PTO had
# backed off 64-fold on an RTT it never sampled, and our client's 60 s handshake deadline came first.
xs="$fx/our-client-xquic-server-hello-lost.evidence.json"
hello='{"kind":"peer-server-hello-never-reached-us","min_lost":5}'
check_conn "xquic's ServerHello lost on every copy, our ClientHello acknowledged (run 48533412200)" "$xs" "$hello" 'assert c["tx_crypto"] == 1 and c["rx_initial_acks"] > 0 and c["rx_initial_crypto"] == 0' Matched NotMatched
check_conn "that connection with an Initial CRYPTO of the server's that reached us" "$xs" "$hello" 'c["rx_initial_crypto"] = 1' NotMatched NotMatched
check_conn "that connection with a Handshake packet of the server's that reached us" "$xs" "$hello" 'c["rx_handshake_crypto"] = 1' NotMatched NotMatched
check_conn "that connection with no ACK of our ClientHello" "$xs" "$hello" 'c["rx_initial_acks"] = 0' NotMatched NotMatched
check_conn "that connection closed by us with an error" "$xs" "$hello" 'c["local_closes"] = [{"space": "transport", "code": 296}]' NotMatched NotMatched
check_conn "that connection with too little loss on its port" "$xs" "$hello" 'test["sim_to_us"][0]["delivered"] = test["sim_to_us"][0]["datagrams"] - 4' NotMatched NotMatched
check_conn "loss on another connection's port" "$xs" "$hello" 'test["sim_to_us"][0]["port"] += 1' NotMatched NotMatched
check_conn "that connection with no port tied to it" "$xs" "$hello" 'del c["wire"]' NotMatched NotMatched
# Run 46795825134, our client against aioquic, handshakecorruption: aioquic's flight arrived whole on its third copy and
# its anti-amplification limit (3 x 1200 bytes) then held it silent; the simulator corrupted all six datagrams carrying
# our Finished before aioquic gave up at 10 s, while the four carrying only our 1-RTT request arrived, unreadable to it.
af="$tmp/fx-our-client-aioquic-finished-corrupted.json"
check_conn "our Finished to aioquic corrupted on all six copies while our probes ran on time (run 46795825134)" "$af" "$probed" 'assert c["bytes_in_flight_before_close"] > 0 and c["rx_handshake_acks"] == 0 and c["wire"]["peer_sent_after_last_rx"] == 0' Matched Matched
check_conn "that connection with a probe later than its PTO, doubled per expiry" "$af" "$probed" 'c["late_probes"] = 1' NotMatched Matched
check_conn "that connection with a probe that left its Handshake space out" "$af" "$probed" 'c["probes_missing_a_space"] = 1' NotMatched Matched
check_conn "that connection is not one where the peer's move was missing: our Finished was in flight" "$af" "$move" '' NotMatched NotMatched
expect "aioquic handshakecorruption expects our lost Finished as well" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["aioquic"]["handshakecorruption"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-move-never-reached-us', 'peer-packets-lost-while-we-probed-on-time', 'sim-lost-every-datagram-to-us']"
# Run 48436401450, our client against haproxy, handshakecorruption: haproxy's first flight arrived whole on its third
# copy; the simulator then corrupted all five datagrams carrying our Finished (the first, then every PTO probe of ours,
# 1.0, 2.0, 4.0 and 8.0 s apart, the next due after our 30 s idle timeout) while the 1-RTT datagrams arrived and
# haproxy, having no Finished, could not read them. Nothing of its was owed.
hf="$tmp/fx-our-client-haproxy-finished-corrupted.json"
check_conn "our Finished to haproxy corrupted on all five copies while our probes ran on time (run 48436401450)" "$hf" "$probed" 'assert c["bytes_in_flight_before_close"] > 0 and c["rx_handshake_acks"] == 0 and c["wire"]["peer_sent_after_last_rx"] == 0 and c["tx_after_last_rx"] == 10' Matched Matched
check_conn "that connection with a probe later than its PTO, doubled per expiry" "$hf" "$probed" 'c["late_probes"] = 1' NotMatched Matched
check_conn "that connection with a probe that left its Handshake space out" "$hf" "$probed" 'c["probes_missing_a_space"] = 1' NotMatched Matched
check_conn "that connection with a datagram of haproxy's that reached us unread" "$hf" "$probed" 'c["wire"]["peer_packets_unread"] = 1' NotMatched Matched
check_conn "that connection is not one where the peer's move was missing: our Finished was in flight" "$hf" "$move" '' NotMatched NotMatched
expect "haproxy handshakecorruption expects our lost Finished as well" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["haproxy"]["handshakecorruption"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-backend-closed-idle-request', 'peer-move-never-reached-us', 'peer-packets-lost-while-we-probed-on-time', 'peer-reset-duplicated-request']"

# A failed cell is judged on every attempt that failed: a first attempt that shows the signature does not excuse a
# retry that does not.
both='{"kind":"any-of","signatures":[{"kind":"peer-move-never-reached-us","ended_by":"our-idle-timeout","idle_s":30},{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"our-idle-timeout","idle_s":30}]}'
attempts_case() { # <name> <signature json> <evidence file> <retry result or none> <python on e and t, or empty> <row text> <exit>
  rm -rf "$tmp/att" && mkdir "$tmp/att"
  printf '{"our-client":{"xq":{"handshakecorruption":{"flaky":{"why":"peer and simulator: lost","signature":%s}}}}}' "$2" >"$tmp/att-exp.json"
  runner "$tmp/att/our-client__xq.json" handshakecorruption:failed
  [ "$4" = none ] || runner "$tmp/att/our-client__xq.retry" "handshakecorruption:$4"
  python3 - "$3" "$5" "$tmp/att/our-client__xq.evidence.json" <<'PY'
import json, sys
e = json.load(open(sys.argv[1]))
e["peer"] = "xq"
t = e["tests"]["handshakecorruption"]
exec(sys.argv[2])
json.dump(e, open(sys.argv[3], "w"))
PY
  local out rc
  out="$(python3 "$script" judge "$tmp/att-exp.json" "$tmp/att")"
  rc=$?
  expect_rc "$1: exit" "$rc" "$7"
  expect "$1" "$out" "$6"
}
move_only='{"kind":"peer-move-never-reached-us","ended_by":"our-idle-timeout","idle_s":30}'
attempts_case "one failed attempt that shows the signature is accepted" "$move_only" "$xa" none '' \
  "| flaky (signature) | our-client | xq | handshakecorruption | failed | flaky | quiche-client-b3343f80e8af00001784df4e5e4c4627.sqlog: everything of ours acknowledged" 0
attempts_case "one failed attempt that does not show the signature is a regression" "$move_only" "$xa" none 't["connections"][0]["wire"]["peer_delivered_after_last_rx"] = 1' \
  "| REGRESSION | our-client | xq | handshakecorruption | failed | flaky | failed, but not as peer-move-never-reached-us" 1
attempts_case "two failed attempts that each show a listed signature are accepted" "$both" "$xt" failed '' \
  "attempt 1: peer-move-never-reached-us: quiche-client-b3343f80e8af00001784df4e5e4c4627.sqlog" 0
attempts_case "each attempt's own signature is named" "$both" "$xt" failed '' \
  "attempt 2: peer-packets-lost-while-we-probed-on-time: quiche-client-7893e318b57de01a3a725eaba6620052.sqlog" 0
attempts_case "a second attempt the signature does not show is a regression though the first shows it" "$move_only" "$xt" failed '' \
  "| REGRESSION | our-client | xq | handshakecorruption | failed | flaky | failed in attempt 2, but not as peer-move-never-reached-us" 1
attempts_case "a first attempt the signature does not show is a regression though the second shows it" "$move_only" "$xt" failed \
  'e["tests"]["handshakecorruption"] = dict(t["retry"], retry=t)' \
  "| REGRESSION | our-client | xq | handshakecorruption | failed | flaky | failed in attempt 1, but not as peer-move-never-reached-us" 1
attempts_case "a failed retry with no evidence of it is a regression" "$both" "$xa" failed '' \
  "| REGRESSION | our-client | xq | handshakecorruption | failed | flaky | no evidence of attempt 2 to check the any-of signature against" 1
attempts_case "a retry that passed leaves the first attempt's failure as flaky" "$move_only" "$xt" succeeded '' \
  "| flaky | our-client | xq | handshakecorruption | retried | flaky |" 0
# The checked-in expectation for xquic's handshakecorruption accepts the two real response-lost connections and
# nothing that is not the peer's move.
real_cell() { # <name> <evidence file> <python on e and t> <row text>
  rm -rf "$tmp/real" && mkdir "$tmp/real"
  runner "$tmp/real/our-client__xquic.json" handshakecorruption:failed
  python3 - "$2" "$3" "$tmp/real/our-client__xquic.evidence.json" <<'PY'
import json, sys
e = json.load(open(sys.argv[1]))
t = e["tests"]["handshakecorruption"]
exec(sys.argv[2])
json.dump(e, open(sys.argv[3], "w"))
PY
  expect "$1" "$(python3 "$script" judge "$here/../../../test-harness/quic-interop/expectations.json" "$tmp/real")" "$4"
}
row="| flaky (signature) | our-client | xquic | handshakecorruption | failed | flaky |"
reg="| REGRESSION | our-client | xquic | handshakecorruption | failed | flaky |"
real_cell "the expectation accepts the first real connection" "$xa" '' "$row"
real_cell "the expectation accepts the second real connection" "$xb" '' "$row"
real_cell "the expectation rejects data of ours in flight" "$xa" 't["connections"][0]["bytes_in_flight_before_close"] = 1200' "$reg"
real_cell "the expectation rejects a peer datagram that arrived after our last receipt" "$xb" 't["connections"][0]["wire"]["peer_delivered_after_last_rx"] = 1' "$reg"
real_cell "the expectation rejects a client that never held HANDSHAKE_DONE nor a Handshake ACK" "$xa" 'c = t["connections"][0]; del c["handshake_done_rx_ms"]; c["rx_handshake_acks"] = 0' "$reg"
real_cell "the expectation rejects the Finished-lost connection of the second attempt" "$xf" '' "$reg"
real_cell "the expectation accepts the ServerHello-lost connection" "$xs" '' "$row"
real_cell "the expectation rejects a ServerHello-lost connection with no ACK of our ClientHello" "$xs" 't["connections"][0]["rx_initial_acks"] = 0' "$reg"

# The extractor keeps the retry's own record beside the first attempt's, and nothing when there was none.
python3 -I "$extract" "$tmp/logs2" our-client p "$tmp/ev-retry.json" "$tmp/logs2"
expect_rc "the extractor reads a retry's logs" $? 0
expect "the retry's record has the shape of the first attempt's" "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["handshake"]; r=t["retry"]; print(sorted(set(t)-{"retry"}) == sorted(r), len(r["connections"]) == len(t["connections"]), "retry" in r)' "$tmp/ev-retry.json")" "True True False"
python3 -I "$extract" "$tmp/logs2" our-client p "$tmp/ev-noretry.json" "$tmp/no-such-retry-logs"
expect "a test with no retry has no retry record" "$(python3 -c 'import json,sys; print(any("retry" in t for t in json.load(open(sys.argv[1]))["tests"].values()))' "$tmp/ev-noretry.json")" "False"
python3 -I "$extract" "$tmp/logs2" our-client p "$tmp/ev-plain.json"
expect "the four-argument form is unchanged" "$(python3 -c 'import json,sys; print(any("retry" in t for t in json.load(open(sys.argv[1]))["tests"].values()))' "$tmp/ev-plain.json")" "False"

bad="$(python3 "$script" judge <(echo '{"our-client":{"p":{"handshakeloss":{"flaky":{"why":"x","signature":{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"peer-gave-up","idle_s":30}}}}}}') "$tmp/ok" 2>&1 >/dev/null)"
expect "peer-gave-up takes no idle_s" "$bad" "takes exactly ['ended_by']"
bad="$(python3 "$script" judge <(echo '{"our-client":{"p":{"handshakeloss":{"flaky":{"why":"x","signature":{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"whenever"}}}}}}') "$tmp/ok" 2>&1 >/dev/null)"
expect "ended_by is a closed set" "$bad" "ended_by is one of ['our-idle-timeout', 'peer-gave-up', 'peer-closed', 'peer-reset']"

# Run 45430954348, our client against kwik, rebind-port. Attempt 1: the transfer finished at the simulator's last
# rebinding, our client closed with NO_ERROR from the new port, kwik answered that CONNECTION_CLOSE with a
# PATH_CHALLENGE (its qlog: close received at 10384 ms, challenge sent at 10385 ms) and the runner failed the test
# for a challenge without a response. Attempt 2: the rebinding dropped the 15 datagrams in flight to us, we had
# nothing of ours in flight to send, and kwik retransmitted to the old port for 30 s until our idle timeout.
rebind="$here/fixtures/quic-interop-rebind-kwik"
unchallenged='{"kind":"peer-challenge-never-reached-our-open-connection"}'
closed="$rebind/closed-before-the-challenge.evidence.json"
check_kind "a challenge that came after our close" "$unchallenged" our-client "$(cat "$closed")" Matched
check_kind "a challenge we received and did not answer is ours" "$unchallenged" our-client "$(sed 's/"path_responses_tx": 2/"path_responses_tx": 1/' "$closed")" NotMatched
check_kind "a client that failed is not the signature" "$unchallenged" our-client "$(sed 's/"client": 0/"client": 1/' "$closed")" NotMatched
check_kind "a close with an error is not the signature" "$unchallenged" our-client "$(sed 's/"code": 0,/"code": 10,/' "$closed")" NotMatched
check_kind "a connection we never closed is not the signature" "$unchallenged" our-client "$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); d["connections"][0]["local_closes"]=[]; print(json.dumps(d))' "$closed")" NotMatched
check_kind "no unanswered challenge is not the signature" "$unchallenged" our-client "$(sed 's/"unanswered_path_challenges": 1/"unanswered_path_challenges": 0/' "$closed")" NotMatched
check_kind "a request of ours left unfinished is not the signature" "$unchallenged" our-client "$(sed 's/"our_streams_unfinished": 0/"our_streams_unfinished": 1/' "$closed")" NotMatched
stalled='{"kind":"peer-move-never-reached-us","ended_by":"our-idle-timeout","idle_s":30}'
check_kind "a flight lost to the rebinding, then 30 s of silence" "$stalled" our-client "$(cat "$rebind/stalled-after-rebind.evidence.json")" Matched
expect "kwik rebind-port allows the challenge after our close and a rebinding inside its handshake, not our silence" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["kwik"]["rebind-port"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-challenge-never-reached-our-open-connection', 'peer-packets-lost-while-we-probed-on-time']"

# Run 46834558231, our client against kwik, on a runner that answered every test more slowly than the passing run's
# (kwik's first answer 240 ms after our first Initial there, 170 ms in run 46822512714): the simulator's first
# rebinding (1 s after its own start) fell 249 to 336 ms after our first Initial, inside kwik's handshake, and kwik
# sent its handshake flight and every re-send to our old address, which the simulator drops as an unknown binding.
# rebind-addr, both attempts: kwik's first Initial reached us, nothing after it; rebind-port: the rebinding came just
# before kwik's first answer, so nothing of kwik's ever reached us (its 14 datagrams all went to our old port). Our
# client probed on time from the new address until its idle timeout.
inside="$rebind/rebind-inside-handshake.evidence.json"
before="$rebind/rebind-before-first-answer.evidence.json"
check_kind "a rebinding inside the peer's handshake, its flight sent to our old address" "$probed" our-client "$(cat "$inside")" Matched
check_kind "a rebinding before the peer's first answer, nothing of its reaching us" "$probed" our-client "$(cat "$before")" Matched
never() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); c=t["connections"][0]; exec(sys.argv[2]); print(json.dumps(t))' "$before" "$1"; }
check_kind "a connection that never heard a peer that never sent to it is not the signature" "$probed" our-client "$(never 'c["wire"]["peer_sent_after_last_rx"] = 0')" NotMatched
check_kind "a never-heard connection the captures do not tie to its 4-tuple is not the signature" "$probed" our-client "$(never 'del c["wire"]')" NotMatched
check_kind "a never-heard connection that ended before its idle timeout is not the signature" "$probed" our-client "$(never 'c["end_ms"] = 29000.0')" NotMatched
check_kind "a never-heard connection whose probe came late is not the signature" "$probed" our-client "$(never 'c["late_probes"] = 1')" NotMatched
check_kind "a never-heard connection that closed itself is not the signature" "$probed" our-client "$(never 'c["local_closes"] = [{"space": "transport", "code": 0}]')" NotMatched
check_kind "a never-heard connection with nothing of ours in flight is not the probing kind" "$probed" our-client "$(never 'c["bytes_in_flight_before_close"] = 0')" NotMatched
check_kind "a never-heard connection is never the peer's move" "$stalled" our-client "$(cat "$before")" NotMatched
expect "kwik rebind-addr allows a rebinding inside its handshake" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["our-client"]["kwik"]["rebind-addr"]["flaky"]["signature"])' "$here/../../../test-harness/quic-interop/expectations.json")" "{'kind': 'peer-packets-lost-while-we-probed-on-time', 'ended_by': 'our-idle-timeout', 'idle_s': 30}"

# Run 46800469127, our client against lsquic, rebind-addr: at the first address rebinding lsquic sent one
# PATH_CHALLENGE (e4baa78cd2f81de2) to the new address; it is in the server-side capture and not in the client-side
# one, and lsquic never repeated it. Our client probed from the new address while lsquic kept sending to the old one
# until 9.8 s, when it validated the path our probe arrived on; we answered all six challenges that reached us, the
# download finished, we closed with NO_ERROR and exited 0. The runner failed the test for the lost challenge alone.
lost="$here/fixtures/quic-interop-rebind-lsquic/challenge-lost-before-us.evidence.json"
lostkind='{"kind":"peer-challenge-lost-before-us"}'
mutate() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); exec(sys.argv[2]); print(json.dumps(t))' "$lost" "$1"; }
check_kind "a challenge on the peer's side of the link that never reached ours" "$lostkind" our-client "$(cat "$lost")" Matched
check_kind "the same failure is not the idle-timeout kind (the connection recovered and finished)" '{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"our-idle-timeout","idle_s":30}' our-client "$(cat "$lost")" NotMatched
check_kind "an unanswered challenge that reached us is ours" "$lostkind" our-client "$(mutate 't["wire_path_frames"]["challenges_reached_us"].append("e4baa78cd2f81de2")')" NotMatched
check_kind "a challenge that reached us without our response is ours" "$lostkind" our-client "$(mutate 't["wire_path_frames"]["our_responses"].remove("c5d48ec938121895")')" NotMatched
check_kind "a challenge the peer's side never shows is not lost by the simulator" "$lostkind" our-client "$(mutate 't["wire_path_frames"]["peer_sent_challenges"].remove("e4baa78cd2f81de2")')" NotMatched
check_kind "no challenge reaching us at all is not the signature" "$lostkind" our-client "$(mutate 't["wire_path_frames"]["challenges_reached_us"] = []')" NotMatched
check_kind "a client that failed is not the signature" "$lostkind" our-client "$(mutate 't["exits"]["client"] = 1')" NotMatched
check_kind "a failed download check is not the signature" "$lostkind" our-client "$(mutate 't["runner"]["download_checks_failed"] = 1')" NotMatched
check_kind "no decrypted captures (tshark absent) is not the signature" "$lostkind" our-client "$(mutate 'del t["wire_path_frames"]')" NotMatched
check_kind "our server is not the signature's role" "$lostkind" our-server "$(cat "$lost")" NotMatched
expect "lsquic rebind-addr allows the lost challenge and the stall it causes, nothing else" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["lsquic"]["rebind-addr"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-challenge-lost-before-us', 'peer-packets-lost-while-we-probed-on-time']"

# The extractor reads the runner's unanswered challenge data and download checks, and, through tshark, the path
# frames on each side of the link (a stand-in tshark answers per capture).
d5="$tmp/logs5/lsquic_ditchoom/rebind-addr"
mkdir -p "$d5/sim" "$d5/client" "$tmp/fake-bin"
: >"$d5/sim/trace_node_left.pcap"; : >"$d5/sim/trace_node_right.pcap"; : >"$d5/client/keys.log"
{
  printf "Check of downloaded files succeeded.\n"
  printf "PATH_CHALLENGE without a PATH_RESPONSE: ['e4:ba:a7:8c:d2:f8:1d:e2']\n"
  printf "Container exits: b'client exited with code 0'\n"
} >"$d5/output.txt"
cat >"$tmp/fake-bin/tshark" <<'SH'
#!/bin/sh
for a in "$@"; do case "$a" in
  *trace_node_right.pcap) printf '193.167.100.100\te4baa78cd2f81de2\t\t0x1a\t443\n193.167.100.100\tbb:25:af:2d:d8:75:1b:13\t\t0x1a\t443\n193.167.0.71\t\tbb25af2dd8751b13\t0x02,0x1b\t40000\n' ;;
  *trace_node_left.pcap) printf '193.167.100.100\tbb25af2dd8751b13\t\t0x1a\t443\n193.167.0.100\t\tbb25af2dd8751b13\t0x02,0x1b\t40000\n193.167.100.100\taa11\t\t0x1a\t443\n193.167.0.100\t\t\t0x000000000000001c\t40000\n193.167.100.100\tcc33\t\t0x1a\t443\n' ;;
esac; done
SH
chmod +x "$tmp/fake-bin/tshark"
PATH="$tmp/fake-bin:$PATH" python3 -I "$extract" "$tmp/logs5" our-client lsquic "$tmp/ev5.json"
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["rebind-addr"]; print(t["runner"]["unanswered_path_challenge_data"], t["runner"]["download_checks_passed"], t["wire_path_frames"])' "$tmp/ev5.json")"
expect "the extractor reads challenge data on each side of the link" "$ev" "['e4baa78cd2f81de2'] 1 {'challenges_reached_us': ['aa11', 'bb25af2dd8751b13', 'cc33'], 'open_and_unanswered': ['aa11'], 'our_responses': ['bb25af2dd8751b13'], 'peer_sent_challenges': ['bb25af2dd8751b13', 'e4baa78cd2f81de2']}"
# A migrating client's moves: each by its printed result, and the challenges that left for one that was not carried, from the ports
# that probed and that no carried move names. Move 2 hung after two, 4 was let pass, 5 hung after none, 7 after one.
d7="$tmp/logs7/nginx_ditchoom/transfer"
mkdir -p "$d7/sim" "$d7/client" "$tmp/moves-bin"
: >"$d7/sim/trace_node_left.pcap"; : >"$d7/sim/trace_node_right.pcap"; : >"$d7/client/keys.log"
echo "client  | MIGRATION move=1 afterBytes=9 result=Succeeded port=50001 attempts=1 tookMs=5" >"$d7/output.txt"
printf 'MIGRATION move=%s tookMs=5\n' "1 afterBytes=9 result=Succeeded port=50001 attempts=1" "2 afterBytes=9 result=Hung (not carried within 20s; path marks [])" \
  "3 afterBytes=9 result=Succeeded port=50003 attempts=2" "4 afterBytes=9 result=NoSpareConnectionId attempts=5" "5 afterBytes=9 result=Hung (x)" \
  "6 afterBytes=9 result=Succeeded port=50006 attempts=1" "7 afterBytes=9 result=Hung (x)" >"$d7/client/container.log"
cat >"$tmp/moves-bin/tshark" <<'SH'
#!/bin/sh
for port in 50001 50002 50002 50003 50006 50007; do printf '193.167.0.100\tab%s\t\t0x1a\t%s\n' "$port" "$port"; done
printf '193.167.100.100\tcd50009\t\t0x1a\t443\n'
SH
chmod +x "$tmp/moves-bin/tshark"
moves_seen() { # <PATH>
  PATH="$1" "$(command -v python3)" -I "$extract" "$tmp/logs7" our-client-migrating nginx "$tmp/ev7.json"
  python3 -c 'import json,sys; print([(m["result"], m.get("path_challenges_tx")) for m in json.load(open(sys.argv[1]))["tests"]["transfer"]["moves"]])' "$tmp/ev7.json"
}
expect "the extractor counts the challenges sent for each move that was not carried" "$(moves_seen "$tmp/moves-bin:$PATH")" \
  "[('Succeeded', None), ('Hung', 2), ('Succeeded', None), ('NoSpareConnectionId', None), ('Hung', 0), ('Succeeded', None), ('Hung', 1)]"
mkdir -p "$tmp/no-tshark"
expect "without tshark a move's challenges are unknown, never none" "$(moves_seen "$tmp/no-tshark")" \
  "[('Succeeded', None), ('Hung', None), ('Succeeded', None), ('NoSpareConnectionId', None), ('Hung', None), ('Succeeded', None), ('Hung', None)]"
py="$(command -v python3)"
PATH="$tmp/no-tshark" "$py" -I "$extract" "$tmp/logs5" our-client lsquic "$tmp/ev6.json"
ev="$(python3 -c 'import json,sys; print("wire_path_frames" in json.load(open(sys.argv[1]))["tests"]["rebind-addr"])' "$tmp/ev6.json")"
expect "without tshark the path frames are absent, never empty" "$ev" "False"

# The extractor counts the challenges that reached our connection and the responses it sent, and the runner's
# verdict on a challenge that got no response.
d="$tmp/logs3/p_ditchoom/rebind-port"
mkdir -p "$d/client/qlog"
{
  printf '{"time":10,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"path_challenge"}]}}\n'
  printf '{"time":11,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"path_response"}]}}\n'
  printf '{"time":20,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"path_challenge"},{"frame_type":"stream","stream_id":1}]}}\n'
  printf '{"time":21,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"path_response"}]}}\n'
  printf '{"time":30,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"connection_close","error_space":"transport","error_code":0}]}}\n'
} >"$d/client/qlog/quiche-client-4.sqlog"
printf "2026-11-24 16:14:55,150 PATH_CHALLENGE without a PATH_RESPONSE: ['ea:66:37:ec:24:d1:0e:f3']\nclient exited with code 0\n" >"$d/output.txt"
python3 -I "$extract" "$tmp/logs3" our-client p "$tmp/ev3.json"
expect_rc "the extractor reads a rebinding test" $? 0
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["rebind-port"]; c=t["connections"][0]; print(c["path_challenges_rx"], c["path_responses_tx"], t["runner"], t["exits"])' "$tmp/ev3.json")"
expect "the extractor counts challenges, responses and the runner's unanswered challenge" "$ev" "2 2 {'unanswered_path_challenge_data': ['ea6637ec24d10ef3'], 'unanswered_path_challenges': 1} {'client': 0}"

# The extractor reads, from the server-side capture, each new address the peer server sent to and whether its first
# datagram there reached the client-side capture. Here the peer's first datagram to the rebound address is lost and
# its second is delivered.
d="$tmp/logs4/p_ditchoom/rebind-addr"
mkdir -p "$d/sim"
python3 - "$d/sim" <<'PY'
import socket, struct, sys

def capture(path, datagrams):
    shb = struct.pack("<IIIHHq", 0x0A0D0D0A, 28, 0x1A2B3C4D, 1, 0, -1) + struct.pack("<I", 28)
    idb = struct.pack("<IIHHI", 1, 20, 1, 0, 0) + struct.pack("<I", 20)
    blocks = [shb, idb]
    for at, (src, sport), (dst, dport), payload in datagrams:
        udp = struct.pack(">HHHH", sport, dport, 8 + len(payload), 0) + payload
        ip = struct.pack(">BBHHHBBH4s4s", 0x45, 0, 20 + len(udp), 0, 0, 64, 17, 0, socket.inet_aton(src), socket.inet_aton(dst))
        frame = b"\0" * 12 + b"\x08\x00" + ip + udp
        padded = frame + b"\0" * (-len(frame) % 4)
        length = 32 + len(padded)
        blocks.append(struct.pack("<IIIIIII", 6, length, 0, at >> 32, at & 0xFFFFFFFF, len(frame), len(frame)) + padded + struct.pack("<I", length))
    with open(path, "wb") as f:
        f.write(b"".join(blocks))

server, client, rebound = ("193.167.100.100", 443), ("193.167.0.100", 1000), ("193.167.0.224", 2000)
capture(f"{sys.argv[1]}/trace_node_right.pcap", [(1, server, client, b"\x40old"), (2, server, rebound, b"\x40challenge"), (3, server, rebound, b"\x40data")])
capture(f"{sys.argv[1]}/trace_node_left.pcap", [(1, server, client, b"\x40old"), (4, server, client, b"\x40data")])
PY
python3 -I "$extract" "$tmp/logs4" our-client p "$tmp/ev4.json"
expect_rc "the extractor reads both captures of a rebinding test" $? 0
ev="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tests"]["rebind-addr"]["peer_new_destinations"])' "$tmp/ev4.json")"
expect "the extractor finds the peer's lost first datagram to the rebound address" "$ev" "[{'datagrams': 2, 'first_delivered': False, 'last_to': True, 'our_bytes': 0, 'peer_bytes': 15, 'to': '193.167.0.224:2000'}]"

# The extractor counts the peer's stateless resets: datagrams ending in a token the peer gave the connection in a
# NEW_CONNECTION_ID frame (the qlog has the tokens; the evidence names only their ids). The bytes on each new address
# are counted up to the first reset.
d="$tmp/logs7/p_ditchoom/transfer"
mkdir -p "$d/sim" "$d/client/qlog"
token=0123456789abcdef0123456789abcdef
printf '{"time":10,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT"},"frames":[{"frame_type":"new_connection_id","sequence_number":3,"connection_id":"aa","stateless_reset_token":"%s"}]}}\n' "$token" >"$d/client/qlog/quiche-client-7.sqlog"
python3 - "$d/sim" "$token" <<'PY'
import socket, struct, sys

def capture(path, datagrams):
    shb = struct.pack("<IIIHHq", 0x0A0D0D0A, 28, 0x1A2B3C4D, 1, 0, -1) + struct.pack("<I", 28)
    idb = struct.pack("<IIHHI", 1, 20, 1, 0, 0) + struct.pack("<I", 20)
    blocks = [shb, idb]
    for at, (src, sport), (dst, dport), payload in datagrams:
        udp = struct.pack(">HHHH", sport, dport, 8 + len(payload), 0) + payload
        ip = struct.pack(">BBHHHBBH4s4s", 0x45, 0, 20 + len(udp), 0, 0, 64, 17, 0, socket.inet_aton(src), socket.inet_aton(dst))
        frame = b"\0" * 12 + b"\x08\x00" + ip + udp
        padded = frame + b"\0" * (-len(frame) % 4)
        length = 32 + len(padded)
        blocks.append(struct.pack("<IIIIIII", 6, length, 0, at >> 32, at & 0xFFFFFFFF, len(frame), len(frame)) + padded + struct.pack("<I", length))
    with open(path, "wb") as f:
        f.write(b"".join(blocks))

server, client, moved = ("193.167.100.100", 443), ("193.167.0.100", 1000), ("193.167.0.100", 2000)
reset = b"\x45" + b"\x11" * 8 + bytes.fromhex(sys.argv[2])
wrong = b"\x45" + b"\x11" * 8 + b"\x22" * 16
flow = [(1, server, client, b"\x40old"), (2, moved, server, b"\x40probe"), (3, server, moved, b"\x40challenge"), (4, moved, server, b"\x40ack"),
        (5, server, moved, reset), (6, moved, server, b"\x40ping"), (7, server, moved, wrong)]
capture(f"{sys.argv[1]}/trace_node_right.pcap", flow)
capture(f"{sys.argv[1]}/trace_node_left.pcap", flow)
PY
python3 -I "$extract" "$tmp/logs7" our-client p "$tmp/ev7.json"
expect_rc "the extractor reads a test the peer reset" $? 0
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["transfer"]; print(t["connections"][0]["peer_stateless_resets"], t["peer_new_destinations"])' "$tmp/ev7.json")"
expect "the extractor counts the reset bearing the peer's token, and the bytes before it" "$ev" "{'datagrams': 1, 'id_seqs': [3]} [{'datagrams': 3, 'first_delivered': True, 'last_to': True, 'our_bytes': 10, 'peer_bytes': 10, 'reset_after_s': 0.0, 'to': '193.167.0.100:2000'}]"
expect "the evidence never holds a reset token" "$(grep -c "$token" "$tmp/ev7.json")" "0"

# Run 46805783156, our client against xquic, rebind-addr, both attempts: at the first rebinding, inside xquic's slow
# start, the simulator's full 25-packet queue drops xquic's first PATH_CHALLENGE to the new address (the server-side
# capture has it, the client-side one does not); xquic challenges again 0.7 s later, our client answers that and
# every other challenge, and the runner fails the test for the lost one. The passing run before it (46800469127) is
# the negative: no unanswered challenge, every first datagram delivered.
lost="$here/fixtures/quic-interop-new-path-challenge-lost"
tonew='{"kind":"peer-challenge-to-new-address-lost"}'
xq="$lost/xquic-rebind-addr.evidence.json"
check_kind "the peer's first datagram to a rebound address lost" "$tonew" our-client "$(cat "$xq")" Matched
check_kind "a passing rebinding is not the signature" "$tonew" our-client "$(cat "$lost/xquic-rebind-addr-passed.evidence.json")" NotMatched
check_kind "a challenge we received and did not answer is ours" "$tonew" our-client "$(sed 's/"path_responses_tx": 6/"path_responses_tx": 5/' "$xq")" NotMatched
check_kind "a client that failed is not the challenge-lost signature" "$tonew" our-client "$(sed 's/"client": 0/"client": 1/' "$xq")" NotMatched
check_kind "a delivered first datagram is not the signature" "$tonew" our-client "$(sed 's/"first_delivered": false/"first_delivered": true/' "$xq")" NotMatched
check_kind "the signature is about the peer server" "$tonew" our-server "$(cat "$xq")" NotMatched

# Run 46834558231, our client against picoquic, rebind-port and rebind-addr: the first rebinding fell 369 and 381 ms
# after our first Initial, inside picoquic's slow start (45 datagrams to us in the 25 ms before it; 17 in the passing
# run 46822512714, where it fell at 558 and 599 ms), and the simulator's full 25-packet queue dropped picoquic's
# PATH_CHALLENGE to the new address, sent 0.1 ms after our first datagram from it. picoquic validated the path with
# later challenges, our client answered both that reached it, downloaded every file and exited 0. The passing run's
# rebind-port is the negative.
pq="$lost/picoquic-rebind-port.evidence.json"
check_kind "picoquic's first datagram to a rebound port lost" "$tonew" our-client "$(cat "$pq")" Matched
check_kind "picoquic's passing rebinding is not the signature" "$tonew" our-client "$(cat "$lost/picoquic-rebind-port-passed.evidence.json")" NotMatched
check_kind "a picoquic challenge we received and did not answer is ours" "$tonew" our-client "$(sed 's/"path_responses_tx": 2/"path_responses_tx": 1/' "$pq")" NotMatched
check_kind "a picoquic rebinding our client failed is not the signature" "$tonew" our-client "$(sed 's/"client": 0/"client": 1/' "$pq")" NotMatched
for t in rebind-addr rebind-port; do
  expect "picoquic $t expects its lost challenge" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["our-client"]["picoquic"][sys.argv[2]]["flaky"]["signature"]["kind"])' "$here/../../../test-harness/quic-interop/expectations.json" "$t")" "peer-challenge-to-new-address-lost"
done

# Run 48730266695, our client against aioquic, rebind-addr: aioquic's first datagram to the first new address (its
# PATH_CHALLENGE, 1.09 s) is on the server-side capture and never on ours; it validated the path with a later
# challenge, our client answered both challenges that reached it, downloaded every file and exited 0, and the runner
# failed the test for the lost one. The expectation had only the "did not challenge first" signature, so the cell
# read as an unexplained failure.
aq="$lost/aioquic-rebind-addr.evidence.json"
check_kind "aioquic's first datagram to a rebound address lost" "$tonew" our-client "$(cat "$aq")" Matched
check_kind "an aioquic challenge we received and did not answer is ours" "$tonew" our-client "$(sed 's/"path_responses_tx": 2/"path_responses_tx": 1/' "$aq")" NotMatched
check_kind "an aioquic rebinding our client failed is not the signature" "$tonew" our-client "$(sed 's/"client": 0/"client": 1/' "$aq")" NotMatched
check_kind "a delivered aioquic first datagram is not the signature" "$tonew" our-client "$(sed 's/"first_delivered": false/"first_delivered": true/' "$aq")" NotMatched
expect "aioquic rebind-addr expects its first packet unchallenged or its challenge lost" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["aioquic"]["rebind-addr"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-challenge-to-new-address-lost', 'peer-server-did-not-challenge-new-path-first']"

# Run 48805909475, our client against ngtcp2, rebind-port: ngtcp2's first datagram to the first new port (a
# PATH_CHALLENGE) is on the server-side capture and never on ours; ngtcp2 sent 16 challenges, 7 reached us and our client
# answered all 7 (7 rx, 7 tx), downloaded every file and exited 0, and the runner failed the test for the one that never
# reached us. The cell expected only peer-server-did-not-challenge-new-path-first.
ng="$lost/ngtcp2-rebind-port.evidence.json"
check_kind "ngtcp2's first datagram to a rebound port lost" "$tonew" our-client "$(cat "$ng")" Matched
check_kind "an ngtcp2 challenge we received and did not answer is ours" "$tonew" our-client "$(sed 's/"path_responses_tx": 7/"path_responses_tx": 6/' "$ng")" NotMatched
check_kind "an ngtcp2 rebinding our client failed is not the signature" "$tonew" our-client "$(sed 's/"client": 0/"client": 1/' "$ng")" NotMatched
check_kind "a delivered ngtcp2 first datagram is not the signature" "$tonew" our-client "$(sed 's/"first_delivered": false/"first_delivered": true/' "$ng")" NotMatched
expect "ngtcp2 rebind-port expects its first packet unchallenged or its challenge lost" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["ngtcp2"]["rebind-port"]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-challenge-to-new-address-lost', 'peer-server-did-not-challenge-new-path-first']"

# Run 48817267116, our client against msquic, rebind-addr: the simulator's last rebinding fell 9 ms before our
# CONNECTION_CLOSE (the download was done), msquic answered our first packet from the new address with a
# PATH_CHALLENGE that reached our side 13 ms after our close, and the runner failed the test for that challenge. The
# client-side capture holds it (so it is not the lost-challenge signature); our client answered both challenges
# that reached it while open, closed with NO_ERROR and exited 0.
mq="$lost/msquic-rebind-addr-closed-before-challenge.evidence.json"
check_kind "a challenge that came after our close, msquic" "$unchallenged" our-client "$(cat "$mq")" Matched
check_kind "a challenge that reached our side is not lost by the simulator" "$tonew" our-client "$(cat "$mq")" NotMatched
check_kind "an msquic challenge we received and did not answer is ours" "$unchallenged" our-client "$(sed 's/"path_responses_tx": 2/"path_responses_tx": 1/' "$mq")" NotMatched
check_kind "an msquic rebinding our client failed is not the signature" "$unchallenged" our-client "$(sed 's/"client": 0/"client": 1/' "$mq")" NotMatched
expect "msquic rebind-addr also allows the challenge after our close" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["msquic"]["rebind-addr"]["flaky"]["signature"]; print("peer-challenge-never-reached-our-open-connection" in [x["kind"] for x in s["signatures"]])' "$here/../../../test-harness/quic-interop/expectations.json")" "True"

# Run 51774515085, the same on a rebound port: the simulator's third rebinding fell in the 23 ms before our CONNECTION_CLOSE, and
# msquic's PATH_CHALLENGE to the new port came out of the simulator's queue 12.4 ms after our close had left. A challenge that was on
# our side of the link while our connection was open is ours to answer, whether our client read it or not.
mc="$lost/msquic-rebind-port-closed-before-challenge.evidence.json"
unread() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["wire_path_frames"]["open_and_unanswered"]=["bb02a2217ac7308b"]; print(json.dumps(t))' "$mc"; }
check_kind "a challenge to a rebound port that came after our close" "$unchallenged" our-client "$(cat "$mc")" Matched
check_kind "a challenge that was there before our close and that we never read is ours" "$unchallenged" our-client "$(unread)" NotMatched
check_kind "a rebind-port challenge we received and did not answer is ours" "$unchallenged" our-client "$(sed 's/"path_responses_tx": 2/"path_responses_tx": 1/' "$mc")" NotMatched
check_kind "a rebind-port failure of our client is not the signature" "$unchallenged" our-client "$(sed 's/"client": 0/"client": 1/' "$mc")" NotMatched
expect "msquic rebind-port also allows the challenge after our close" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["msquic"]["rebind-port"]["flaky"]["signature"]; print("peer-challenge-never-reached-our-open-connection" in [x["kind"] for x in s["signatures"]])' "$here/../../../test-harness/quic-interop/expectations.json")" "True"

# Run 46805783156, our client against lsquic, our-client-migrating: four moves succeeded; at the fourth, lsquic's
# PATH_CHALLENGE to our new port (its first datagram there) was lost in the simulator and never repeated, lsquic sent
# one more datagram there (its PATH_RESPONSE) and kept sending to the old port, and our client idled out.
ls="$lost/lsquic-migrating-transfer.evidence.json"
stayed='{"kind":"peer-stayed-on-old-path-after-its-challenge-was-lost","idle_s":30}'
check_kind "a peer that stayed on the old path after its challenge was lost" "$stayed" our-client-migrating "$(cat "$ls")" Matched
check_kind "a delivered challenge is not the signature" "$stayed" our-client-migrating "$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); d["peer_new_destinations"][-1]["first_delivered"]=True; print(json.dumps(d))' "$ls")" NotMatched
check_kind "a peer that followed our move is not the signature" "$stayed" our-client-migrating "$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); d["peer_new_destinations"][-1]["last_to"]=True; print(json.dumps(d))' "$ls")" NotMatched
check_kind "a connection that did not idle out is not the signature" "$stayed" our-client-migrating "$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); c=d["connections"][0]; c["end_ms"]=c["last_rx_ms"]+5000; print(json.dumps(d))' "$ls")" NotMatched
expect "xquic rebind-addr expects its lost challenge" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["our-client"]["xquic"]["rebind-addr"]["flaky"]["signature"]["kind"])' "$here/../../../test-harness/quic-interop/expectations.json")" "peer-challenge-to-new-address-lost"
# Run 47470116534, our client against xquic, rebind-port, both attempts: as rebind-addr, the first rebinding fell inside
# xquic's slow start (263 ms after our first Initial; it sent 24 Mbit/s into the 10 Mbit/s queue) and the full queue
# tail-dropped its first PATH_CHALLENGE to the new port; our client answered all 6 challenges that reached it.
xp="$lost/xquic-rebind-port.evidence.json"
check_kind "xquic's first datagram to a rebound port lost" "$tonew" our-client "$(cat "$xp")" Matched
check_kind "an xquic rebind-port challenge we received and did not answer is ours" "$tonew" our-client "$(sed 's/"path_responses_tx": 6/"path_responses_tx": 5/' "$xp")" NotMatched
expect "xquic rebind-port expects its lost challenge" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["our-client"]["xquic"]["rebind-port"]["flaky"]["signature"]["kind"])' "$here/../../../test-harness/quic-interop/expectations.json")" "peer-challenge-to-new-address-lost"
# Run 47509845532, our client against msquic, rebind-addr: msquic's one PATH_CHALLENGE to the new address is in the
# server-side capture and not the client-side one, its three retries to the old address were dropped as an unknown
# binding, and it sent nothing after 0.65 s; 2 s later it answered our awaiting-peer PING 0.14 ms after it arrived
# with a stateless reset bearing the token of its id 8, the id the PING was sent on. Our client, which reads a reset
# against every peer id in use, ended there with no close of either side. Each negative changes one fact of ours.
mr="$lost/msquic-rebind-addr-reset.evidence.json"
reset='{"kind":"peer-packets-lost-while-we-probed-on-time","ended_by":"peer-reset"}'
check_kind "msquic's stateless reset after its challenge to the new address was lost" "$reset" our-client "$(cat "$mr")" Matched
check_kind "the same failure did not idle out" "$probed" our-client "$(cat "$mr")" NotMatched
check_kind "an end with no reset of the peer's is not the reset ending" "$reset" our-client "$(sed 's/"datagrams": 1,/"datagrams": 0,/' "$mr")" NotMatched
check_kind "a connection we closed ourselves is not ended by the peer's reset" "$reset" our-client "$(sed 's/"local_closes": \[\]/"local_closes": [{"code": 0, "space": "transport"}]/' "$mr")" NotMatched
check_kind "a probe later than its PTO is ours" "$reset" our-client "$(sed 's/"late_probes": 0/"late_probes": 1/' "$mr")" NotMatched
check_kind "a packet of the peer's that reached us and was never read is ours" "$reset" our-client "$(sed 's/"peer_packets_unread": 0/"peer_packets_unread": 1/' "$mr")" NotMatched
check_kind "a truncated qlog proves no end" "$reset" our-client "$(sed 's/"qlog_end": "whole"/"qlog_end": "truncated"/' "$mr")" NotMatched
expect "msquic rebind-addr allows its reset after the lost challenge" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["msquic"]["rebind-addr"]["flaky"]["signature"]; print([x.get("ended_by") for x in s["signatures"] if x["kind"] == "peer-packets-lost-while-we-probed-on-time"])' "$here/../../../test-harness/quic-interop/expectations.json")" "['our-idle-timeout', 'peer-reset']"
# Run 47585159990, our client against msquic, rebind-port: the same, on a rebound port. msquic's one challenge to port
# 57607 is in the server-side capture and not the client-side one, its six retries went to the old port, it sent only
# 99-byte datagrams (three times our acknowledgements) until 1.06 s, and answered our PING at 3.06 s with a stateless
# reset bearing the token of its id 8, the id the PING was sent on. Our client did not move.
mp="$lost/msquic-rebind-port-reset.evidence.json"
check_kind "msquic's stateless reset after its challenge to the rebound port was lost" "$reset" our-client "$(cat "$mp")" Matched
check_kind "a rebind-port packet of the peer's that reached us and was never read is ours" "$reset" our-client "$(sed 's/"peer_packets_unread": 0/"peer_packets_unread": 1/' "$mp")" NotMatched
check_kind "a rebind-port end with no reset of the peer's is not the reset ending" "$reset" our-client "$(sed 's/"datagrams": 1,/"datagrams": 0,/' "$mp")" NotMatched
check_kind "a rebind-port probe later than its PTO is ours" "$reset" our-client "$(sed 's/"late_probes": 0/"late_probes": 1/' "$mp")" NotMatched
expect "msquic rebind-port allows its reset after the lost challenge" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["msquic"]["rebind-port"]["flaky"]["signature"]; print([x.get("ended_by") for x in s["signatures"] if x["kind"] == "peer-packets-lost-while-we-probed-on-time"])' "$here/../../../test-harness/quic-interop/expectations.json")" "['our-idle-timeout', 'peer-reset']"
# Run 47509845532, our client's active migration against msquic: move 3 was answered at 5.66 s, but msquic's first
# datagram to our new port (its PATH_CHALLENGE) is in the server-side capture and not the client-side one; it sent us
# nothing after 5.81 s and ended the connection with a stateless reset bearing the token of its id 19. Each negative
# changes one fact.
mm="$lost/msquic-migrating-reset.evidence.json"
movereset='{"kind":"peer-reset-after-its-challenge-to-our-last-port-was-lost"}'
check_kind "msquic's reset after its challenge to our last port was lost" "$movereset" our-client-migrating "$(cat "$mm")" Matched
check_kind "a first datagram to our last port that reached us is not the signature" "$movereset" our-client-migrating "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["peer_new_destinations"][-1]["first_delivered"] = True; print(json.dumps(t))' "$mm")" NotMatched
check_kind "a lost first datagram to an earlier port only is not the signature" "$movereset" our-client-migrating "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); d=t["peer_new_destinations"]; d[0]["first_delivered"], d[-1]["first_delivered"] = False, True; print(json.dumps(t))' "$mm")" NotMatched
check_kind "an end with no reset of the peer's is not the signature" "$movereset" our-client-migrating "$(sed 's/"datagrams": 1,/"datagrams": 0,/' "$mm")" NotMatched
check_kind "a connection we closed ourselves is not ended by the peer's reset" "$movereset" our-client-migrating "$(sed 's/"local_closes": \[\]/"local_closes": [{"code": 0, "space": "transport"}]/' "$mm")" NotMatched
check_kind "a peer client's lost datagram is not the signature" "$movereset" our-server "$(cat "$mm")" NotMatched
expect "msquic active-migration expects its reset after the lost challenge" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["our-client-migrating"]["msquic"]["active-migration"]["flaky"]["signature"]["kind"])' "$here/../../../test-harness/quic-interop/expectations.json")" "peer-reset-after-its-challenge-to-our-last-port-was-lost"
for t in transfer active-migration; do
  expect "lsquic migrating $t allows its crash and its lost challenge" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client-migrating"]["lsquic"][sys.argv[2]]["flaky"]["signature"]; print(sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json" "$t")" "['peer-process-died', 'peer-stayed-on-old-path-after-its-challenge-was-lost']"
done

# Run 46834558231, our client against haproxy, handshakecorruption: haproxy reset our request (final size 0), which it
# received once and whole; its log shows its frontend reading GET /pink-full-mittens and its lighttpd backend closing
# with no response, 6.0 s after the exchange before had closed (lighttpd closes a keep-alive connection idle 5 s). In
# the same run's handshakeloss the one reset request came 5.36 s after the exchange before; the 45 answered ones came
# at most 4.53 s after theirs.
hb="$here/fixtures/quic-interop-haproxy-backend/handshakecorruption.evidence.json"
idlekind='{"kind":"peer-backend-closed-idle-request","idle_s":5}'
backend() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); exec(sys.argv[2]); print(json.dumps(t))' "$hb" "$1"; }
check_kind "a request the peer's backend closed under it after idling" "$idlekind" our-client "$(cat "$hb")" Matched
check_kind "the duplicate kind does not explain a request sent once" '{"kind":"peer-reset-duplicated-request"}' our-client "$(cat "$hb")" NotMatched
check_kind "a backend idle for less than idle_s is not the signature" "$idlekind" our-client "$(backend 't["peer_backend_unanswered"][0]["backend_idle_ms"] = 4530.0')" NotMatched
check_kind "a backend close with no idle time known is not the signature" "$idlekind" our-client "$(backend 'del t["peer_backend_unanswered"][0]["backend_idle_ms"]')" NotMatched
check_kind "a reset the peer's log does not account for is not the signature" "$idlekind" our-client "$(backend 't["peer_backend_unanswered"] = []')" NotMatched
check_kind "more resets than backend closes is not the signature" "$idlekind" our-client "$(backend 't["connections"][0]["peer_resets"].append({"final_size": 0, "our_copies": 1, "stream_id": 4})')" NotMatched
check_kind "a backend close with no reset is not the signature" "$idlekind" our-client "$(backend 'for c in t["connections"]: c["peer_resets"] = []')" NotMatched
check_kind "a reset after part of the answer is not the signature" "$idlekind" our-client "$(backend 'for c in t["connections"]:
    for r in c["peer_resets"]: r["final_size"] = 1024')" NotMatched
check_kind "our server is not the signature's role" "$idlekind" our-server "$(cat "$hb")" NotMatched
bad="$(python3 "$script" judge <(echo '{"our-client":{"p":{"handshakeloss":{"flaky":{"why":"x","signature":{"kind":"peer-backend-closed-idle-request"}}}}}}') "$tmp/ok" 2>&1 >/dev/null)"
expect "the backend kind takes its idle_s" "$bad" "peer-backend-closed-idle-request takes exactly a positive integer idle_s"
for t in handshakecorruption handshakeloss; do
  expect "haproxy $t allows its backend's idle close" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["haproxy"][sys.argv[2]]["flaky"]["signature"]; print("peer-backend-closed-idle-request" in [x["kind"] for x in s["signatures"]])' "$here/../../../test-harness/quic-interop/expectations.json" "$t")" "True"
done

# The extractor reads, from a haproxy server's log, each request its backend closed with no response and how long the
# backend had idled before it: a reply is not listed, and the first request has no idle time.
d="$tmp/logs7/haproxy_ditchoom/handshakeloss"
mkdir -p "$d/server"
cat >"$d/server/log.txt" <<'LOG'
<0>2026-12-02T07:56:20.000000+00:00 [00|quic|2|x.c:1] trace
00000000:fe.clireq[fc80:ffffffff]: GET /first HTTP/1.0
00000000:be.closed[ffff:0012]
<0>2026-12-02T07:56:21.000000+00:00 [00|quic|2|x.c:1] trace
00000001:fe.clireq[fc80:ffffffff]: GET /answered HTTP/1.0
00000001:be.srvrep[fc80:0012]: HTTP/1.0 200 OK
<0>2026-12-02T07:56:21.500000+00:00 [00|quic|2|x.c:1] trace
00000001:be.closed[ffff:0012]
<0>2026-12-02T07:56:26.860000+00:00 [00|quic|2|x.c:1] trace
00000002:fe.clireq[fc80:ffffffff]: GET /dropped HTTP/1.0
00000002:be.srvcls[ffff:0012]
00000002:be.closed[ffff:0012]
LOG
python3 -I "$extract" "$tmp/logs7" our-client haproxy "$tmp/ev7.json"
expect "the extractor lists the requests the peer's backend closed unanswered" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tests"]["handshakeloss"]["peer_backend_unanswered"])' "$tmp/ev7.json")" "[{'path': '/first'}, {'backend_idle_ms': 5360.0, 'path': '/dropped'}]"

# neqo's zerortt against our server (2026-11-26): the client declares its own 0-RTT stream data lost about 5 ms
# after sending it, before any ACK can arrive, and re-sends it in 1-RTT, so the runner fails it for sending too
# much there. The fixtures are the real failing run trimmed to the relevant lines; the two negatives change one
# fact each (no early Lost line; a 0-RTT packet our server dropped), and both still carry the runner's symptom.
zr="$here/fixtures/quic-interop-zerortt-neqo"
zrkind='{"kind":"peer-resent-0rtt-it-declared-lost"}'
for v in failing no-early-lost server-dropped-0rtt; do
  python3 -I "$extract" "$zr/$v/logs" our-server neqo "$tmp/zr-$v.json"
  expect_rc "the extractor reads the zerortt $v capture" $? 0
done
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["zerortt"]; c=t["connections"][0]; print(t["runner"], t["peer_resumed_connections"], c["rx_0rtt_packets"], c["dropped_0rtt_packets"])' "$tmp/zr-failing.json")"
expect "the extractor reads the runner's verdict, the client's losses before its first ACK and our 0-RTT receipts" "$ev" "{'one_rtt_overrun': True} [{'connection': '58028b24b8e2d20c', 'lost_stream_before_first_ack': 6}] 2 0"
ev="$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1]))["tests"]["zerortt"]; print(t["runner"], t["peer_resumed_connections"], t["connections"][0]["dropped_0rtt_packets"])' "$tmp/zr-no-early-lost.json")"
expect "no Lost line means none before the first ACK" "$ev" "{'one_rtt_overrun': True} [{'connection': '58028b24b8e2d20c', 'lost_stream_before_first_ack': 0}] 0"
ev="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tests"]["zerortt"]["connections"][0]["dropped_0rtt_packets"])' "$tmp/zr-server-dropped-0rtt.json")"
expect "the extractor counts the 0-RTT packet our server dropped" "$ev" "1"
zr_case() { # <name> <fixture> <expected>
  expect "$1" "$(python3 - "$script" "$zrkind" "$tmp/zr-$2.json" "$1" <<'PY'
import importlib.util, json, sys
spec = importlib.util.spec_from_file_location("gate", sys.argv[1])
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)
raw = json.loads(sys.argv[2])
kind = raw.pop("kind")
test = json.load(open(sys.argv[3]))["tests"]["zerortt"]
print(f"{sys.argv[4]}: {type(gate.SIGNATURES[kind](raw).match(test, 'client')).__name__}")
PY
)" "$1: $3"
}
zr_case "a client that re-sent 0-RTT data it declared lost, with every 0-RTT packet received" failing Matched
zr_case "a runner failure with no early Lost line is not the signature" no-early-lost NotMatched
zr_case "a 0-RTT packet our server dropped is not the signature" server-dropped-0rtt NotMatched
# The checked-in expectation: a matching failure and a pass are green, any other failure is red.
python3 - "$here/../../../test-harness/quic-interop/expectations.json" "$tmp/zr-exp.json" <<'PY'
import json, sys
entry = json.load(open(sys.argv[1]))["our-server"]["neqo"]["zerortt"]
json.dump({"our-server": {"neqo": {"zerortt": entry}}}, open(sys.argv[2], "w"))
PY
mkdir "$tmp/zr"
runner "$tmp/zr/our-server__neqo.json" zerortt:failed
cp "$tmp/zr-failing.json" "$tmp/zr/our-server__neqo.evidence.json"
out="$(python3 "$script" judge "$tmp/zr-exp.json" "$tmp/zr" --stale=fail)"
expect_rc "the checked-in zerortt expectation keeps the matching failure green" $? 0
expect "the matching failure is shown as a proven flaky" "$out" "| flaky (signature) | our-server | neqo | zerortt | failed | flaky |"
runner "$tmp/zr/our-server__neqo.json" zerortt:succeeded
out="$(python3 "$script" judge "$tmp/zr-exp.json" "$tmp/zr" --stale=fail)"
expect_rc "the checked-in zerortt expectation keeps a pass green" $? 0
runner "$tmp/zr/our-server__neqo.json" zerortt:failed
for v in no-early-lost server-dropped-0rtt; do
  cp "$tmp/zr-$v.json" "$tmp/zr/our-server__neqo.evidence.json"
  out="$(python3 "$script" judge "$tmp/zr-exp.json" "$tmp/zr" --stale=fail)"
  expect_rc "a zerortt failure shown as $v fails the gate" $? 1
  expect "a zerortt failure shown as $v is a regression" "$out" "| REGRESSION | our-server | neqo | zerortt | failed | flaky | failed, but not as peer-resent-0rtt-it-declared-lost"
done

# Run 48163806185. our-server / xquic / handshakeloss: one download of 50 was 758 of 1024 bytes. Our server sent the
# response with its FIN whole, then each byte again on three PTOs, the simulator cut every copy and the client's
# acknowledgements, and our server idled out. our-server / quiche / handshakecorruption: the runner's 300 s ended while
# the stock quiche client was in the closing period of its last connection (its smoothed RTT 9.8 s), every connection of
# ours having finished with the client. Each fixture is the extractor's evidence for that cell, no key material in it;
# every negative below changes only what our server did.
resent="$fx/our-server-xquic-resent-response-unacked.evidence.json"
closing="$fx/our-server-quiche-client-closing-at-limit.evidence.json"
signature_cell() { # <name> <fixture> <peer> <test> <python on e, t and c (the first connection)> <row text>
  rm -rf "$tmp/sc" && mkdir "$tmp/sc"
  runner "$tmp/sc/our-server__$3.json" "$4:failed"
  python3 - "$2" "$4" "$5" "$tmp/sc/our-server__$3.evidence.json" <<'PY'
import json, sys
e = json.load(open(sys.argv[1]))
t = e["tests"][sys.argv[2]]
c = t["connections"][0]
exec(sys.argv[3])
json.dump(e, open(sys.argv[4], "w"))
PY
  expect "$1" "$(python3 "$script" judge "$here/../../../test-harness/quic-interop/expectations.json" "$tmp/sc")" "$6"
}
ok="| flaky (signature) | our-server | xquic | handshakeloss | failed | flaky | peer-never-acked-our-resent-response:"
bad="| REGRESSION | our-server | xquic | handshakeloss | failed | flaky | failed, but not as any-of"
signature_cell "the expectation accepts a response resent three times and never acknowledged" "$resent" xquic handshakeloss '' "$ok"
signature_cell "a server that resent only twice is a regression" "$resent" xquic handshakeloss 'c["our_unacked_streams"][0]["min_sends_of_unacked"] = 3' "$bad"
signature_cell "a server that never sent the whole response is a regression" "$resent" xquic handshakeloss 'c["our_unacked_streams"][0]["sent_whole"] = False' "$bad"
signature_cell "a server that never finished the stream is a regression" "$resent" xquic handshakeloss 'c["our_unacked_streams"] = []' "$bad"
signature_cell "a server that reset the stream is a regression" "$resent" xquic handshakeloss 'c["our_unacked_streams"][0]["reset_by_us"] = True' "$bad"
signature_cell "a server that closed with an error is a regression" "$resent" xquic handshakeloss 'c["local_closes"] = [{"space": "transport", "code": 10}]' "$bad"
signature_cell "a server that closed, even cleanly, did not idle out" "$resent" xquic handshakeloss 'c["local_closes"] = [{"space": "application", "code": 0}]' "$bad"
signature_cell "a server whose probe came late is a regression" "$resent" xquic handshakeloss 'c["late_probes"] = 1' "$bad"
signature_cell "a server whose probe left out a space is a regression" "$resent" xquic handshakeloss 'c["probes_missing_a_space"] = 1' "$bad"
signature_cell "a client that closed is not one that went silent" "$resent" xquic handshakeloss 'c["peer_closes"] = [{"space": "application", "code": 0}]' "$bad"
signature_cell "a client that reset a stream is not one that went silent" "$resent" xquic handshakeloss 'c["peer_resets"] = [{"stream_id": 0, "final_size": 0, "our_copies": 4}]' "$bad"
signature_cell "a connection that ended before our idle timeout is a regression" "$resent" xquic handshakeloss 'c["end_ms"] = c["last_rx_ms"] + 5000' "$bad"
signature_cell "a truncated qlog proves no absence" "$resent" xquic handshakeloss 'c["qlog_end"] = "truncated"' "$bad"
other='t["connections"][1]'
signature_cell "a short file served by a different, healthy-looking connection is a regression" "$resent" xquic handshakeloss 'x = t["connections"][1]; x["our_unacked_streams"] = []; t["requests_served"] = [{"path": "yellow-delighted-skirt", "session": x["qlog"].split("-")[2].split(".")[0]}]' "$bad"
signature_cell "two short files with one unexplained is a regression" "$resent" xquic handshakeloss 't["runner"]["short_downloads"].append({"file": "other-file", "expected": 1024, "downloaded": 100}); t["runner"]["download_checks_failed"] = 2' "$bad"
signature_cell "a failed download check that is not a short file is a regression" "$resent" xquic handshakeloss 't["runner"]["download_checks_failed"] = 2' "$bad"
signature_cell "a short file with no REQUEST line is a regression" "$resent" xquic handshakeloss 't["requests_served"] = []' "$bad"
signature_cell "a short file with two serving sessions is a regression" "$resent" xquic handshakeloss 't["requests_served"].append({"path": "yellow-delighted-skirt", "session": "0" * 32})' "$bad"
signature_cell "a response of another size than the file is a regression" "$resent" xquic handshakeloss 't["runner"]["short_downloads"][0]["expected"] = 2000' "$bad"
signature_cell "bytes past what the client holds that were acknowledged are a regression" "$resent" xquic handshakeloss 'c["our_unacked_streams"][0]["unacked_ranges"] = [[0, 900]]' "$bad"
signature_cell "a client that holds more than the unacknowledged range starts at is a regression" "$resent" xquic handshakeloss 'c["our_unacked_streams"][0]["unacked_ranges"] = [[800, 1024]]' "$bad"
signature_cell "a download that was not short is not this failure" "$resent" xquic handshakeloss 'del t["runner"]["short_downloads"]' "$bad"
ok="| flaky (signature) | our-server | quiche | handshakecorruption | failed | flaky | peer-client-was-closing-when-the-runner-stopped:"
bad="| REGRESSION | our-server | quiche | handshakecorruption | failed | flaky | failed, but not as any-of"
last='t["connections"][4]'
signature_cell "the expectation accepts a client still closing when the runner stopped" "$closing" quiche handshakecorruption '' "$ok"
signature_cell "a server probe later than its PTO is a regression" "$closing" quiche handshakecorruption "$last"'["late_probes"] = 1' "$bad"
signature_cell "a server probe that left out a space is a regression" "$closing" quiche handshakecorruption "$last"'["probes_missing_a_space"] = 1' "$bad"
signature_cell "a server that closed with an error is a regression" "$closing" quiche handshakecorruption "$last"'["local_closes"] = [{"space": "transport", "code": 10}]' "$bad"
signature_cell "a connection the client neither closed nor finished is a regression" "$closing" quiche handshakecorruption 'x = t["connections"][3]; x["peer_finished_connection"] = False; x["peer_closes"] = []' "$bad"
signature_cell "a client that closed with an error is not done" "$closing" quiche handshakecorruption "$last"'["peer_closes"] = [{"space": "application", "code": 10}]' "$bad"
signature_cell "a client whose last close never reached us is a regression" "$closing" quiche handshakecorruption "$last"'["peer_closes"] = []' "$bad"
signature_cell "a client that had finished draining was not what the runner waited for" "$closing" quiche handshakecorruption 't["peer_connections"][-1]["closed"] = True' "$bad"
signature_cell "a client that sent no close was not closing" "$closing" quiche handshakecorruption 't["peer_connections"][-1]["close_sent"] = False' "$bad"
signature_cell "an earlier client connection still open is a regression" "$closing" quiche handshakecorruption 't["peer_connections"][0]["closed"] = False' "$bad"
signature_cell "no time limit is not a runner stop" "$closing" quiche handshakecorruption 'del t["runner"]["time_limit_s"]' "$bad"
signature_cell "a truncated qlog proves no absence of a late probe" "$closing" quiche handshakecorruption "$last"'["qlog_end"] = "truncated"' "$bad"
# Run 52375455194, our-server / quiche / handshakeloss: the 35th of 50 connections took 87.7 s (the client's Finished flight and
# request lost at 2.0 s, our server held to 7200 bytes until 17.56 s, a first RTT sample of 15.56 s, so re-sends at 32.9 s and
# 87.7 s on time for that RTT); the client's own PTO then was 73 s, its closing period three times that, past the runner's 300 s.
# The fixture is the extractor's evidence for five of its 35 connections, no key material in it, without the runner's scenario
# line (with it the gate shows the ledger's verdict for a regression instead of the signature's: the ledger is not in the fixture).
closing_loss="$fx/our-server-quiche-client-closing-at-limit-loss.evidence.json"
ok="| flaky (signature) | our-server | quiche | handshakeloss | failed | flaky | peer-client-was-closing-when-the-runner-stopped:"
bad="| REGRESSION | our-server | quiche | handshakeloss | failed | flaky | failed, but not as any-of"
signature_cell "handshakeloss accepts a client still closing when the runner stopped" "$closing_loss" quiche handshakeloss '' "$ok"
signature_cell "handshakeloss: a server probe later than its PTO is a regression" "$closing_loss" quiche handshakeloss "$last"'["late_probes"] = 1' "$bad"
signature_cell "handshakeloss: a server probe that left out a space is a regression" "$closing_loss" quiche handshakeloss "$last"'["probes_missing_a_space"] = 1' "$bad"
signature_cell "handshakeloss: a server that closed with an error is a regression" "$closing_loss" quiche handshakeloss "$last"'["local_closes"] = [{"space": "transport", "code": 10}]' "$bad"
signature_cell "handshakeloss: a connection the client neither closed nor finished is a regression" "$closing_loss" quiche handshakeloss 'x = t["connections"][3]; x["peer_finished_connection"] = False; x["peer_closes"] = []' "$bad"
signature_cell "handshakeloss: a client whose last close never reached us is a regression" "$closing_loss" quiche handshakeloss "$last"'["peer_closes"] = []' "$bad"
signature_cell "handshakeloss: a client that had finished draining was not what the runner waited for" "$closing_loss" quiche handshakeloss 't["peer_connections"][-1]["closed"] = True' "$bad"
signature_cell "handshakeloss: no time limit is not a runner stop" "$closing_loss" quiche handshakeloss 'del t["runner"]["time_limit_s"]' "$bad"
signature_cell "handshakeloss: a truncated qlog proves no absence of a late probe" "$closing_loss" quiche handshakeloss "$last"'["qlog_end"] = "truncated"' "$bad"

# The extractor's new facts, from records and a client log written by hand.
unacked() { # <python building sent and acked>
  python3 - "$extract" "$1" <<'PY'
import importlib.util, sys
spec = importlib.util.spec_from_file_location("evidence", sys.argv[1])
ev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ev)
exec(sys.argv[2])
PY
}
expect "a response sent whole, resent twice and never acknowledged" "$(unacked 'print(ev.unacked_streams({0: [(7, 0, 100, True), (9, 0, 60, False), (10, 60, 100, True), (11, 0, 60, False), (12, 60, 100, True)]}, set(), set()))')" \
  "[{'stream_id': 0, 'final_size': 100, 'sent_whole': True, 'unacked_bytes': 100, 'unacked_ranges': [[0, 100]], 'min_sends_of_unacked': 3, 'reset_by_us': False}]"
expect "the bytes an acknowledged packet carried are not counted" "$(unacked 'print(ev.unacked_streams({0: [(7, 0, 100, True), (9, 0, 60, False), (10, 60, 100, True)]}, {9}, {0}))')" \
  "[{'stream_id': 0, 'final_size': 100, 'sent_whole': True, 'unacked_bytes': 40, 'unacked_ranges': [[60, 100]], 'min_sends_of_unacked': 2, 'reset_by_us': True}]"
expect "a fully acknowledged stream is not listed" "$(unacked 'print(ev.unacked_streams({0: [(7, 0, 100, True)]}, {7}, set()))')" "[]"
expect "a stream whose FIN was never sent is not listed" "$(unacked 'print(ev.unacked_streams({0: [(7, 0, 100, False)]}, set(), set()))')" "[]"
left='s = {"final_size": 100, "unacked_ranges": [[60, 100]]}; print(ev.ptos_that_left_out(s, [(7, 0, 100, True), (9, 0, 60, False)], {7: 1, 9: 3}, 4))'
expect "PTOs after the last copy of an unacknowledged byte" "$(unacked "$left")" "3"
signature_cell "a stream the probes left out is named" "$resent" xquic handshakeloss 's = c["our_unacked_streams"][0]; s["min_sends_of_unacked"] = 1; s["ptos_that_left_it_out"] = 3' "3 PTOs re-sent nothing of stream 0)"
expect "a gap in what we sent is not sent whole" "$(unacked 'print(ev.unacked_streams({0: [(7, 0, 50, False), (8, 80, 100, True)]}, set(), set())[0]["sent_whole"])')" "False"
cat >"$tmp/quiche-client.log" <<'LOG'
[2026-12-08T21:39:44.0Z INFO  quiche_apps::client] connecting to 193.167.100.100:443 from 0.0.0.0:44462 with scid aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
[2026-12-08T21:39:44.1Z TRACE quiche] aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa tx frm APPLICATION_CLOSE err=0 reason=[6b]
[2026-12-08T21:39:44.2Z INFO  quiche_apps::client] connection closed, recv=5 sent=13 [local_addr=0.0.0.0:44462 peer_addr=193.167.100.100:443 validation_state=Validated
[2026-12-08T21:39:45.0Z INFO  quiche_apps::client] connecting to 193.167.100.100:443 from 0.0.0.0:40600 with scid bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
[2026-12-08T21:39:45.1Z TRACE quiche] bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb tx frm APPLICATION_CLOSE err=0 reason=[6b]
LOG
expect "the client's connections: the first closed, the last still closing" "$(python3 -c '
import importlib.util, sys
spec = importlib.util.spec_from_file_location("evidence", sys.argv[1]); ev = importlib.util.module_from_spec(spec); spec.loader.exec_module(ev)
print(ev.peer_connections(sys.argv[2]))' "$extract" "$tmp/quiche-client.log")" \
  "[{'port': 44462, 'close_sent': True, 'closed': True}, {'port': 40600, 'close_sent': True, 'closed': False}]"

# keyupdate: the peer's client starts key updates against our server, a non-gating cell until a run measures it
# (an unproven flaky entry accepts either outcome); as a client our endpoint answers unsupported (quiche never starts
# an update). The checked-in expectations carry both for every peer.
mkdir "$tmp/ku"
printf '%s' '{"our-client": {"peer": {"handshake": "pass", "keyupdate": "unsupported"}}, "our-server": {"peer": {"handshake": "pass", "keyupdate": {"flaky": "unproven: not yet measured"}}}}' >"$tmp/ku-exp.json"
runner "$tmp/ku/our-client__peer.json" handshake:succeeded keyupdate:unsupported
runner "$tmp/ku/our-server__peer.json" handshake:succeeded keyupdate:failed
out="$(python3 "$script" judge "$tmp/ku-exp.json" "$tmp/ku" --stale=fail)"
expect_rc "a failing keyupdate cell does not gate" $? 0
expect "a failing keyupdate cell is shown as flaky" "$out" "| flaky (unproven) | our-server | peer | keyupdate | failed | flaky |"
runner "$tmp/ku/our-server__peer.json" handshake:succeeded keyupdate:succeeded
out="$(python3 "$script" judge "$tmp/ku-exp.json" "$tmp/ku" --stale=fail)"
expect_rc "a passing keyupdate cell does not gate" $? 0
runner "$tmp/ku/our-server__peer.json" handshake:failed keyupdate:failed
out="$(python3 "$script" judge "$tmp/ku-exp.json" "$tmp/ku")"
expect_rc "keyupdate flakiness does not excuse a failing handshake" $? 1
checked_in="$here/../../../test-harness/quic-interop/expectations.json"
for dir in our-client our-server; do
  jq -e --arg d "$dir" '.[$d] | to_entries | all(.value | has("keyupdate"))' "$checked_in" >/dev/null
  expect_rc "every checked-in $dir peer carries a keyupdate expectation" $? 0
done

# A cell run in shards (test-harness/quic-interop/shards.json): `merge` puts the shards' files together, and the judge
# reads the merged cell as it reads the same cell run in one job.
mkdir -p "$tmp/sh/a" "$tmp/sh/b" "$tmp/sh/whole"
runner "$tmp/sh/a/our-client__peer.json" handshake:succeeded transfer:failed
runner "$tmp/sh/b/our-client__peer.json" zerortt:failed retry:unsupported
runner "$tmp/sh/whole/our-client__peer.json" handshake:succeeded transfer:failed zerortt:failed retry:unsupported
runner "$tmp/sh/a/our-client__peer.retry" transfer:succeeded
runner "$tmp/sh/whole/our-client__peer.retry" transfer:succeeded
printf '{"direction":"our-client","peer":"peer","tests":{"transfer":{"connections":[]}}}' >"$tmp/sh/a/our-client__peer.evidence.json"
printf '{"direction":"our-client","peer":"peer","tests":{"zerortt":{"connections":[]}}}' >"$tmp/sh/b/our-client__peer.evidence.json"
echo "a" >"$tmp/sh/a/our-client__peer.runner.log"
echo "b" >"$tmp/sh/b/our-client__peer.runner.log"
runner "$tmp/sh/a/our-client-migrating__peer.json" transfer:succeeded
echo "MIGRATION-SUMMARY attempted=6 succeeded=6 consecutive=6 firstUnmoved=none" >"$tmp/sh/a/our-client-migrating__peer.summary"
cp "$tmp/sh/a/our-client-migrating__peer."* "$tmp/sh/whole/"
runner "$tmp/sh/whole/our-server__gone.json" handshake:succeeded
runner "$tmp/sh/b/our-server__gone.json" handshake:succeeded
python3 "$script" merge "$tmp/sh/merged" "$tmp/sh/a" "$tmp/sh/b"
expect_rc "merge succeeds" $? 0
want="$(python3 "$script" judge "$tmp/exp.json" "$tmp/sh/whole")"
got="$(python3 "$script" judge "$tmp/exp.json" "$tmp/sh/merged")"
expect_rc "shards of a cell judge as the cell in one job (exit status)" $? 0
[ "$want" = "$got" ] && pass=$((pass + 1)) || { fail=$((fail + 1)); printf 'FAIL merged shards judge differently\n--- one job\n%s\n--- merged\n%s\n' "$want" "$got"; }
expect "the retry of one shard turns its failure into a pass on retry" "$got" "| passed on retry | our-client | peer | transfer | retried | pass |"
expect "evidence of both shards is kept" "$(jq -c '.tests | keys' "$tmp/sh/merged/our-client__peer.evidence.json")" '["transfer","zerortt"]'
expect "a log two shards wrote is kept for each" "$(ls "$tmp/sh/merged" | grep -c 'our-client__peer.shard-.*runner.log')" "2"
printf '{"direction":"our-client","peer":"peer","tests":{"transfer":{}}}' >"$tmp/sh/b/our-client__peer.evidence.json"
# The error annotation goes to stdout: captured here, it must not reach the job log as a red ::error.
dup_out="$(python3 "$script" merge "$tmp/sh/dup" "$tmp/sh/a" "$tmp/sh/b" 2>&1)"
expect_rc "a test that ran in two shards is an error" $? 1
expect "...and names the test" "$(grep -c "tests \['transfer'\] ran in two shards" <<<"$dup_out")" "1"

# ---------------------------------------------------------------------------------------------------------------------
# Tests under a scenario that loses or corrupts datagrams at random (drop-rate, corrupt-rate): the verdict comes from the
# packet ledger (quic-interop-ledger.py) and our qlog, judged by quic-interop-verdict.py. OurFault and Unexplained block;
# ExplainedByLoss and PeerFault do not. A deterministic scenario is judged as before.
cases="$here/fixtures/quic-interop-loss-cases.py"
printf '%s' '{"our-client": {"peer": {"handshakeloss": "pass"}}}' >"$tmp/loss-exp-client.json"
printf '%s' '{"our-server": {"peer": {"handshakeloss": "pass"}}}' >"$tmp/loss-exp-server.json"
loss() { # <direction> <case> [retry-result]   -> $out, $rc
  local direction=$1 case=$2 dir="$tmp/loss-$1-$2"
  rm -rf "$dir"; mkdir -p "$dir"
  python3 "$cases" "$dir" "$direction" "$case"
  runner "$dir/${direction}__peer.json" handshakeloss:failed
  if [ -n "${3:-}" ]; then runner "$dir/${direction}__peer.retry" "handshakeloss:$3"; fi
  out="$(python3 "$script" judge "$tmp/loss-exp-${direction#our-}.json" "$dir")"
  rc=$?
}
blocked() { # <direction> <case> <named verdict> <text>
  loss "$1" "$2"
  expect_rc "$1 $2 blocks" $rc 1
  expect "$1 $2 is $3" "$out" "attempt 1: $3"
  expect "$1 $2 names it" "$out" "$4"
  expect "$1 $2 is a regression row" "$out" "| REGRESSION | $1 | peer | handshakeloss | failed | pass |"
}

loss our-client base
expect_rc "client: data lost in every copy is explained, not blocking" $rc 0
expect "client: explained by the ledger facts" "$out" "ExplainedByLoss: quiche-x.sqlog: peer to us crypto/handshake [0, 725): 3 copies sent, none delivered (last at 3.100 s)"
expect "client: the section lists the failure" "$out" "- **our-client / peer / handshakeloss** (failed; accepted)"
expect "client: the row names the outcome" "$out" "| random loss: ExplainedByLoss | our-client | peer | handshakeloss | failed | pass |"
loss our-server base
expect_rc "server: our answer lost in every copy is explained" $rc 0
expect "server: explained by the ledger facts" "$out" "us to peer stream/0 [0, 1024): 3 copies sent, none delivered (last at 3.100 s)"

# A real failure (CI run 50996946971's cell, rerun on a Linux box): the peer's Handshake CRYPTO [0, 36) was sent four times by lsquic
# and every copy was corrupted by the simulator, so our server held no Finished and the probe due after the last copy had nothing
# to carry. The evidence is the one connection's ledger and qlog facts as the gate wrote them.
printf '%s' '{"our-server": {"peer": {"handshakecorruption": "pass"}}}' >"$tmp/corrupt-exp.json"
dir="$tmp/loss-peer-crypto-4x"; rm -rf "$dir"; mkdir -p "$dir"
cp "$here/fixtures/quic-interop-server-peer-crypto-lost-4x.evidence.json" "$dir/our-server__peer.evidence.json"
runner "$dir/our-server__peer.json" handshakecorruption:failed
out="$(python3 "$script" judge "$tmp/corrupt-exp.json" "$dir")"
expect_rc "server: the peer's CRYPTO sent four times and never delivered does not block" $? 0
expect "server: explained by the ledger facts" "$out" "ExplainedByLoss: quiche-server-07a1b983e89f1801577c5c6c2709c5d4.sqlog: peer to us crypto/handshake [0, 36): 4 copies sent, none delivered (last at 36.267 s)"
expect "server: names the probe that had nothing to carry" "$out" "the probe due at 37.724 s had nothing to carry"

# Two failures of CI run 51389149145 (the fixtures keep the one failing connection each, with its ledger, cut down; no address).
# Our client's handshake never finished and our own handshake deadline ended it (close code 0, no reason): it held no 1-RTT keys,
# so it failed, and the data the peer's server sent for it was lost in every copy. Our server's peer is a client that closes a
# handshake idle for 5 s: its own qlog says so (peer_idle_timeout_ms), and copies of ours that arrived after that reached a
# connection already gone. Without the peer's limit (what the gate used to judge it by: our 30 s) the second is unexplained.
fx="$here/fixtures"
printf '%s' '{"our-client": {"peer": {"handshakeloss": "pass"}}}' >"$tmp/fx-exp-client.json"
printf '%s' '{"our-server": {"peer": {"handshakeloss": "pass"}}}' >"$tmp/fx-exp-server.json"
fxjudge() { # <direction> <fixture> [python mutation of the evidence: e (the test), c (the connection), g (its ledger group)]
  local dir="$tmp/fx-$1-$RANDOM"
  mkdir -p "$dir"
  python3 -I - "$fx/$2" "$dir/$1__peer.evidence.json" "${3:-pass}" <<'PY'
import json, sys
ev = json.load(open(sys.argv[1]))
e = ev["tests"]["handshakeloss"]
c = e["connections"][0]
g = next(iter(e["ledger"]["connections"].values()))
exec(sys.argv[3])
json.dump(ev, open(sys.argv[2], "w"))
PY
  runner "$dir/$1__peer.json" handshakeloss:failed
  out="$(python3 "$script" judge "$tmp/fx-exp-${1#our-}.json" "$dir")"
  rc=$?
}
fxjudge our-client quic-interop-client-handshake-deadline.evidence.json
expect_rc "client: a handshake that our deadline ended, its data lost in every copy, is explained" $rc 0
expect "client: ...by the loss" "$out" "random loss: ExplainedByLoss | our-client"
expect "client: ...the lost data is named" "$out" "peer to us crypto/initial [0, 90): 7 copies sent, none delivered"
fxjudge our-client quic-interop-client-handshake-deadline.evidence.json 'c["wire"]["key_windows"]["1RTT"] = [1.0, None]'
expect_rc "client: the same connection with 1-RTT keys did not fail here: nothing to judge, so it blocks" $rc 1
expect "client: ...it is unexplained" "$out" "no connection of the ledger shows a failure"
fxjudge our-client quic-interop-client-handshake-deadline.evidence.json 'c["probes_missing_a_space"] = 1'
expect_rc "client: a probe that left out a space still blocks" $rc 1
expect "client: ...as our fault" "$out" "OurFault(probe-outstanding-data)"
fxjudge our-client quic-interop-client-handshake-deadline.evidence.json 'o = e["ledger"]["origin_ms"]; c["late_probes"] = 1; sh = c["wire"]["capture_minus_qlog_ms"] - o; c["late_probe_windows"] = [[81780.0 - sh, 82000.0 - sh]]'
expect_rc "client: a probe sent late still blocks" $rc 1
expect "client: ...as our fault" "$out" "OurFault(probe-on-time)"
fxjudge our-client quic-interop-client-handshake-deadline.evidence.json '
for d in g["datagrams"]:
    if d["from"] == "us":
        for p in d["packets"]:
            if p["space"] == "initial":
                p["frames"] = [["ack", [[999, 999]]] if f[0] == "ack" else f for f in p["frames"]]
for d in g["datagrams"]:
    if d["from"] == "peer" and d["fate"] == "delivered":
        d["packets"] = [dict(p, frames=[["crypto", 0, 90]]) if p["space"] == "initial" else p for p in d["packets"]]
c["wire"]["key_windows"]["initial"] = [0.0, None]'
expect "client: ...an Initial of the peer's left unanswered is not excused either" "$out" "OurFault(acknowledge)"

# Run 51774515085, our server and a client whose handshake never finished: five copies of the client's Finished were dropped, our server
# ended the connection 30 s after the last packet it could read, and the sixth copy arrived 0.7 s after that. Our server had no
# transport parameters of the peer's, so it ran by its own idle timeout alone.
own=quic-interop-server-own-idle-before-handshake.evidence.json
fxjudge our-server $own
expect_rc "server: a Finished that arrived after our own idle timeout ended the handshake is explained" $rc 0
expect "server: ...the late copy is named" "$out" "came after its receiver's idle deadline at"
fxjudge our-server $own 'del c["wire"]["our_idle_timeout_ms"]'
expect_rc "server: without our own idle timeout in the evidence it is not explained" $rc 1
fxjudge our-server $own 'c["wire"]["our_idle_timeout_ms"] = 60000.0'
expect_rc "server: a Finished that arrived before our idle timeout is no loss: it blocks" $rc 1
fxjudge our-server $own 'c["probes_missing_a_space"] = 1'
expect "server: ...and a probe of ours that left out a space stays our fault" "$out" "OurFault(probe-outstanding-data)"

fxjudge our-server quic-interop-server-peer-handshake-limit.evidence.json
expect_rc "server: copies that arrived after the peer's own handshake limit are explained" $rc 0
expect "server: ...the late copy is named with the deadline" "$out" "came after its receiver's idle deadline at"
fxjudge our-server quic-interop-server-peer-handshake-limit.evidence.json 'del c["wire"]["peer_idle_timeout_ms"]'
expect_rc "server: without the peer's own limit it is not explained" $rc 1
expect "server: ...it is unexplained" "$out" "every datum the failure needed reached its receiver"
fxjudge our-server quic-interop-server-peer-handshake-limit.evidence.json 'c["wire"]["peer_idle_timeout_ms"] = 30000.0'
expect_rc "server: a peer that waits 30 s makes the same copies timely: it blocks" $rc 1
fxjudge our-server quic-interop-server-peer-handshake-limit.evidence.json 'c["probes_missing_a_space"] = 1'
expect "server: a probe not sent is our fault whatever the peer's limit" "$out" "OurFault(probe-outstanding-data)"
fxjudge our-server quic-interop-server-peer-handshake-limit.evidence.json '
for d in g["datagrams"]:
    if d["from"] == "us":
        for p in d["packets"]:
            if p["space"] == "initial":
                p["frames"] = [["ack", [[999, 999]]] if f[0] == "ack" else f for f in p["frames"]]
for d in g["datagrams"]:
    if d["from"] == "peer" and d["fate"] == "delivered":
        d["packets"] = [dict(p, frames=[["crypto", 0, 90]]) if p["space"] == "initial" else p for p in d["packets"]]
c["wire"]["key_windows"]["initial"] = [0.0, None]'
expect "server: an Initial of the peer's never answered is our fault" "$out" "OurFault(acknowledge)"

# What the extractor writes for the peer's limit: from the peer's own close in its qlog (the time from the event that last
# restarted its idle timer), found by the UDP port; else the handshake limit of that peer, only for a connection that never held
# 1-RTT keys; a peer in neither table has none.
expect "extractor: the peer's own close gives its limit; a peer without one, the handshake table; other peers none" "$(python3 - "$here/../quic-interop-evidence.py" "$tmp" <<'PY'
import importlib.util, json, os, sys
spec = importlib.util.spec_from_file_location("evidence", sys.argv[1]); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
qdir = os.path.join(sys.argv[2], "peer-qlog"); os.makedirs(qdir, exist_ok=True)
def rec(t, name, **data): return json.dumps({"time": t, "name": name, "data": data}) + "\n"
with open(os.path.join(qdir, "a.sqlog"), "w") as f:
    f.write('{"qlog_format":"JSON-SEQ"}\n')
    f.write(rec(0.03, "transport:connection_started", local={"address_v4": {"ip": "x", "port": 41000}}, remote={"address_v4": {"ip": "y", "port": 443}}))
    f.write(rec(0.4, "transport:packet_sent", frames=[{"frame_type": "crypto"}]))
    f.write(rec(0.5, "transport:packet_sent", frames=[{"frame_type": "crypto"}]))
    f.write(rec(2000.0, "transport:packet_sent", frames=[{"frame_type": "ack"}, {"frame_type": "padding"}]))
    f.write(rec(7000.5, "transport:connection_closed", initiator="local", trigger="idle_timeout"))
with open(os.path.join(qdir, "b.sqlog"), "w") as f:
    f.write('{"qlog_format":"JSON-SEQ"}\n')
    f.write(rec(0.03, "transport:connection_started", local={"address_v4": {"ip": "x", "port": 41001}}, remote={"address_v4": {"ip": "y", "port": 443}}))
    f.write(rec(0.4, "transport:packet_sent", frames=[{"frame_type": "crypto"}]))
    f.write(rec(100.0, "transport:packet_received", frames=[{"frame_type": "crypto"}]))
    f.write(rec(150.0, "transport:packet_sent", frames=[{"frame_type": "ack"}]))
    f.write(rec(900.0, "transport:connection_closed", initiator="local", error_code=0, reason=""))
print(m.peer_idle_limits(qdir))
def conns(port, windows): return [{"wire": {"port": port, "key_windows": windows}}]
a, b, c = conns(41000, {"initial": [0, None]}), conns(41002, {"initial": [0, None]}), conns(41002, {"initial": [0, None], "1RTT": [5, None]})
m.attach_peer_idle_limits(a, qdir, "other"); m.attach_peer_idle_limits(b, qdir, "quic-go"); m.attach_peer_idle_limits(c, qdir, "quic-go")
d = conns(41002, {"initial": [0, None]}); m.attach_peer_idle_limits(d, qdir, "other")
print([x[0]["wire"].get("peer_idle_timeout_ms") for x in (a, b, c, d)])
PY
)" "{41000: 7000.1, 443: 7000.1}
[7000.1, 5000.0, None, None]"

blocked our-client late-probe OurFault "OurFault(probe-on-time)"
blocked our-client probe-missing-data OurFault "OurFault(probe-outstanding-data)"
blocked our-client read-intact OurFault "OurFault(read-intact-datagrams)"
blocked our-client no-ack OurFault "OurFault(acknowledge)"
blocked our-server no-ack OurFault "OurFault(acknowledge)"
blocked our-client keyed-1rtt OurFault "OurFault(acknowledge): quiche-x.sqlog: packet 5 of the peer reached us intact in the 1RTT space at 0.070 s"
blocked our-server keyed-1rtt OurFault "OurFault(acknowledge): quiche-x.sqlog: packet 5 of the peer reached us intact in the 1RTT space at 0.070 s"
blocked our-server no-response OurFault "OurFault(respond)"
blocked our-client wrong-content OurFault "OurFault(content)"
blocked our-client crash OurFault "OurFault(process): our client exited with 139"
blocked our-server crash OurFault "OurFault(process): our server exited with 139"
blocked our-client close-error OurFault "OurFault(close)"

blocked our-client truncated-qlog Unexplained "our qlog is truncated"
blocked our-client no-keys Unexplained "no packet ledger: no TLS key log"
blocked our-client no-capture Unexplained "no packet ledger: a simulator capture is absent"
blocked our-client no-ledger Unexplained "the evidence holds no packet ledger"
blocked our-client undecodable Unexplained "1 packet(s) of the ledger could not be decrypted"
blocked our-client all-delivered Unexplained "every datum the failure needed reached its receiver"

loss our-client peer-ignores
expect_rc "a peer that ignored our packet does not block" $rc 0
expect "the peer's fault is named with the packet" "$out" "PeerFault(acknowledge)"
expect "...and reported with the loss" "$out" "ExplainedByLoss"
loss our-server peer-ignores
expect_rc "a peer that ignored our packet does not block (server)" $rc 0
expect "the peer's fault is named (server)" "$out" "PeerFault(acknowledge): quiche-x.sqlog: our packet 20 reached the peer intact in the 1RTT space"

# A packet that reached us before we held the keys of its space (RFC 9001 §5.7: dropped, or kept until the keys exist) was
# never ours to acknowledge: the peer's first 1-RTT packet crossing our lost Handshake flight. The same packet with the keys in
# hand is the fault above.
loss our-client unkeyed-1rtt
expect_rc "client: a packet that reached us before its keys did is not an unacknowledged one" $rc 0
expect "client: ...the failure stays explained by the loss" "$out" "random loss: ExplainedByLoss | our-client"
expect "client: ...and no acknowledge fault is named" "$(grep -c 'OurFault(acknowledge)' <<<"$out")" "0"
loss our-server unkeyed-1rtt
expect_rc "server: a packet that reached us before its keys did is not an unacknowledged one" $rc 0
expect "server: ...and no acknowledge fault is named" "$(grep -c 'OurFault(acknowledge)' <<<"$out")" "0"

# CI run 51721549725 (quinn, handshakecorruption): every copy of our Finished but the last was corrupted, so the peer held no 1-RTT
# keys and could not acknowledge our 1-RTT requests that did arrive (RFC 9001 §5.7): that is not a PeerFault. Its stateless reset,
# sent when our last copy came after its idle deadline, is a datagram nothing decrypts: our qlog counts it, so it is not a gap in
# the keys. The loss explains the failure. A datagram nothing decrypts that our qlog did not count as a reset still blocks.
loss our-client finished-lost
expect_rc "client: a Finished lost in every copy in time, 1-RTT requests the peer could not read, its reset: explained" $rc 0
expect "client: ...by the loss" "$out" "ExplainedByLoss: quiche-x.sqlog: us to peer crypto/handshake [0, 36): 4 copies sent, none delivered in time"
expect "client: ...no fault of the peer's is named for the packets it could not read" "$(grep -c 'PeerFault(' <<<"$out")" "0"
expect "client: ...and its stateless reset is not an unreadable packet" "$(grep -c 'could not be decrypted' <<<"$out")" "0"
loss our-client finished-lost-no-reset
expect_rc "client: the same datagram our qlog did not count as a reset is a packet nobody could read, and blocks" $rc 1
expect "client: ...unexplained" "$out" "1 packet(s) of the ledger could not be decrypted"

# CI run 52226228159 (lsquic, handshakecorruption): our server had given the connection up, the client sent on, and we answered with
# stateless resets. Those are ours and no gap in the keys; the same datagram from an open connection, as large as what it answers, or
# answering nothing, still blocks.
loss our-server own-reset
expect_rc "server: our stateless reset after our connection ended is not an unreadable packet" $rc 0
expect "server: ...the loss explains the failure" "$out" "ExplainedByLoss"
expect "server: ...and nothing is called unreadable" "$(grep -c 'could not be decrypted' <<<"$out")" "0"
blocked our-server own-reset-too-large Unexplained "1 packet(s) of the ledger could not be decrypted"
blocked our-server own-reset-while-open Unexplained "1 packet(s) of the ledger could not be decrypted"
blocked our-server own-reset-unasked Unexplained "1 packet(s) of the ledger could not be decrypted"

# CI run 52250186102 (aioquic's server, handshakecorruption): the runner counts the server's Initial source ids and said "Expected 50
# handshakes. Got: 51". Our client opened 50 connections and every download arrived: the server answered one of them three times with
# an id, every datagram corrupted, dropped it, and made a new connection (a new id) for the same client. Explained only when all of that
# holds; our own server doing it is our fault; any other count blocks.
loss our-client extra-handshake
expect_rc "client: a surplus handshake that is the server's second connection for one client of ours, its first answers all lost, is explained" $rc 0
expect "client: ...by the loss, with both ids" "$out" "ExplainedByLoss: the runner counted 2 handshakes for 1 expected: the server's 2 datagram(s) with an earlier source id were all lost or corrupted"
expect "client: ...naming the ids" "$out" "source id e5e5e5e5e5e5e5e5 then 5858585858585858"
blocked our-client extra-handshake-answer-arrived Unexplained "the server's datagram with its earlier source id e5e5e5e5e5e5e5e5 reached us"
blocked our-client extra-handshake-opened-two Unexplained "our client opened 2 connection(s)"
blocked our-client extra-handshake-two-extra Unexplained "the runner counted 2 handshake(s) too many, and the ledger shows 1 server source id(s)"
blocked our-client extra-handshake-lower Unexplained "no connection of the ledger shows a failure"
blocked our-client extra-handshake-missing-download Unexplained "our client did not finish every download"
blocked our-server extra-handshake OurFault "OurFault(one-connection-per-client)"

# A copy that arrives after its receiver's idle deadline (RFC 9000 §10.1, the effective idle timeout after the later of the
# last packet the receiver could read and its first ack-eliciting send after that) reached a connection that was gone: it is
# no delivery. Without the idle timeout in the evidence, or with a copy in time, or with a probe of ours late, nothing changes.
for direction in our-client our-server; do
  loss $direction late-copy
  expect_rc "$direction: every copy before the receiver's idle deadline lost, one after it delivered, is explained" $rc 0
  expect "$direction: ...the late copy is named with the deadline" "$out" "came after its receiver's idle deadline at"
  loss $direction timely-copy
  expect "$direction: a copy delivered before the deadline is a delivery, not explained by the idle deadline" "$(grep -c "idle deadline" <<<"$out")" "0"
  # The client's has nothing else to explain it; the server's copy reached a peer that never acknowledged it (a PeerFault, reported).
  if [ "$direction" = our-client ]; then
    expect_rc "$direction: ...it blocks" $rc 1
    expect "$direction: ...nothing in the ledger accounts for the failure" "$out" "every datum the failure needed reached its receiver"
  else
    expect "$direction: ...the peer's silence is named instead" "$out" "PeerFault(acknowledge)"
  fi
  loss $direction late-copy-no-idle
  expect_rc "$direction: no idle timeout in the evidence, the rule is not applied" $rc 1
  expect "$direction: ...the failure stays unexplained" "$out" "every datum the failure needed reached its receiver"
  blocked $direction late-copy-late-probe OurFault "OurFault(probe-on-time)"
done

# The anti-amplification limit (RFC 9000 §8.1) holds a server's probe back: a late probe it explains is no fault; the same
# probe is one when the address was validated, when the allowance had room, and always for a client.
loss our-server amplification
expect_rc "a probe held back by the amplification limit is not a fault" $rc 0
expect "...the allowance is shown" "$out" "could not go before the connection ended at 9.000 s: the anti-amplification allowance (RFC 9000 §8.1) was 0 bytes, 1200 needed"
blocked our-server amplification-validated OurFault "OurFault(probe-on-time)"
loss our-server nothing-owed
expect_rc "a probe with nothing outstanding to carry is no fault" $rc 0
expect "...and says why" "$out" "had nothing to carry: every CRYPTO, STREAM and HANDSHAKE_DONE byte of ours in a space we held keys for was acknowledged"
blocked our-server amplification-room OurFault "OurFault(probe-on-time)"

# A deterministic scenario is judged as it always was: no ledger is read and the row is today's.
loss our-client deterministic
expect_rc "a failed deterministic cell still blocks" $rc 1
expect "...as a plain regression" "$out" "| REGRESSION | our-client | peer | handshakeloss | failed | pass |"
expect "...with no ledger section" "$(grep -c 'Random-loss failures' <<<"$out")" "0"

# Both attempts are judged, and a missing retry's evidence is not a pass.
loss our-client base failed
expect "the retry attempt has no evidence" "$out" "attempt 2: Unexplained: no evidence of this attempt"
expect_rc "...and blocks" $rc 1
# A cell that passed on its retry stays accepted; its first attempt's verdict is reported.
rm -rf "$tmp/loss-retried"; mkdir "$tmp/loss-retried"
python3 "$cases" "$tmp/loss-retried" our-client late-probe
runner "$tmp/loss-retried/our-client__peer.json" handshakeloss:failed
runner "$tmp/loss-retried/our-client__peer.retry" handshakeloss:succeeded
out="$(python3 "$script" judge "$tmp/loss-exp-client.json" "$tmp/loss-retried")"
expect_rc "a retried cell is still accepted" $? 0
expect "its first attempt's verdict is reported" "$out" "- **our-client / peer / handshakeloss** (retried and passed; accepted)"
expect "...with the fault the ledger shows" "$out" "attempt 1: OurFault(probe-on-time)"

# A flaky cell whose signature does not match the failure falls to the ledger's verdict instead of a bare regression.
printf '%s' '{"our-client": {"peer": {"handshakeloss": {"flaky": {"why": "peer: never re-sends", "signature": {"kind": "peer-never-resent-server-hello"}}}}}}' >"$tmp/loss-flaky.json"
loss our-client base
out="$(python3 "$script" judge "$tmp/loss-flaky.json" "$tmp/loss-our-client-base")"
expect_rc "a flaky cell, signature unmatched, explained by the ledger, passes" $? 0
python3 "$cases" "$tmp/loss-our-client-late-probe" our-client late-probe
out="$(python3 "$script" judge "$tmp/loss-flaky.json" "$tmp/loss-our-client-late-probe")"
expect_rc "a flaky cell with our fault in the ledger blocks" $? 1

# The scenarios that lose or corrupt at random are exactly the four tests the runner defines with a rate: the evidence
# reads the scenario from the runner's output, and this fails when the runner gains or loses one.
expect "random scenarios of the vendored runner" "$(python3 - "$here/../../../test-harness/quic-interop/runner/testcases_quic.py" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
found = []
for cls in re.split(r"\nclass ", text)[1:]:
    name = re.search(r'def name\(\):\s+return "([^"]+)"', cls)
    scenario = re.search(r'return "(drop-rate|corrupt-rate) ', cls)
    if name and scenario:
        found.append(name.group(1))
print(",".join(sorted(found)))
PY
)" "handshakecorruption,handshakeloss,transfercorruption,transferloss"

# The ledger's reading of the two captures and of tshark's frames (quic-interop-ledger.py).
expect "ledger: delivered, corrupted and lost datagrams, and the frames of an ACK" "$(python3 - "$here/../quic-interop-ledger.py" <<'PY'
import importlib.util, json, sys
spec = importlib.util.spec_from_file_location("ledger", sys.argv[1]); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
dgram = lambda t, payload: (t, "193.167.0.100", 5000, "193.167.100.100", 443, payload)
sent = [dgram(0.0, b"aaaa"), dgram(1.0, b"bbbb"), dgram(2.0, b"cccc"), dgram(3.0, b"dd")]
arrived = [dgram(15.0, b"aaaa"), dgram(17.0, b"bXbb")]
print([f for f, _ in m.fates(sent, arrived)])
frame = json.loads('{"quic.frame_type": "0x2", "quic.ack.largest_acknowledged": "20", "quic.ack.first_ack_range": "1", "quic.ack.ack_range_count": "2", "x": {"quic.ack.gap": "0", "quic.ack.ack_range": "3"}, "y": {"quic.ack.gap": "4", "quic.ack.ack_range": "0"}}')
print(m.frame_of(frame))
packed = json.loads('{"quic": {"a": "1"}, "quic": {"b": "2"}}', object_pairs_hook=m.keep_duplicates)
print(len(packed["quic"]))
PY
)" "['delivered', 'corrupted', 'lost', 'lost']
['ack', [[19, 20], [14, 17], [8, 8]]]
2"

# Rebinding tests against the stock quiche server, nginx and neqo (runs of 2026-12-15, commit a6e46bc22). The extractor
# reads what the simulator did to the client's address (each move, each datagram sent to an address it no longer
# routes), the runner's empty downloads by file name, nginx's own log line, how many connection ids we issued and the
# peer retired, the bytes each unfinished request stream held, and, from the peer's qlog, where each byte range our
# received response lacks was sent and whether it ever was again.
d8="$tmp/logs8/quiche_ditchoom/rebind-port"
mkdir -p "$d8/client/qlog" "$d8/server/qlog"
cat >"$d8/output.txt" <<'EOF'
sim     | Packets: 3 1s:  rebinding: 193.167.0.100:1000 -> 193.167.0.100:2000
sim     | 1.5s: unknown binding for destination 193.167.0.100:1000, dropping packet
sim     | 1.6s: unknown binding for destination 193.167.0.100:1000, dropping packet
server  | 2026/12/15 18:52:31 [info] 22#0: *2 quic no available client ids for new path while handling decrypted packet, client: 193.167.0.100
2026-12-15 19:55:08,890 File size of /tmp/client_download_x/surprised-many-tractor doesn't match. Original: 32 bytes, downloaded: 0 bytes.
2026-12-15 19:55:08,890 Test failed: took longer than 60s.
EOF
{
  # We received stream 0's bytes 0-10 and 30-50 (FIN at 50) in packets 1 and 3; the peer's packet 2 (bytes 10-30) never arrived.
  printf '\x1e{"time":1,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT","packet_number":1},"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"raw":{"payload_length":10}}]}}\n'
  printf '\x1e{"time":2,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT","packet_number":3},"frames":[{"frame_type":"stream","stream_id":0,"offset":30,"fin":true,"raw":{"payload_length":20}}]}}\n'
  printf '\x1e{"time":3,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":9},"frames":[{"frame_type":"ack","acked_ranges":[[1],[3]]},{"frame_type":"new_connection_id","sequence_number":1,"retire_prior_to":0}]}}\n'
  printf '\x1e{"time":4,"name":"quic:packet_received","data":{"header":{"packet_type":"1RTT","packet_number":5},"frames":[{"frame_type":"stream","stream_id":1,"offset":0,"raw":{"payload_length":23}}]}}\n'
} >"$d8/client/qlog/quiche-client-1.sqlog"
{
  printf '\x1e{"time":1,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":1},"frames":[{"frame_type":"stream","stream_id":0,"offset":0,"raw":{"payload_length":10}}]}}\n'
  printf '\x1e{"time":1,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":2},"frames":[{"frame_type":"stream","stream_id":0,"offset":10,"raw":{"payload_length":20}}]}}\n'
  printf '\x1e{"time":2,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":3},"frames":[{"frame_type":"stream","stream_id":0,"offset":30,"fin":true,"raw":{"payload_length":20}}]}}\n'
  printf '\x1e{"time":2,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":4},"frames":[{"frame_type":"path_challenge"}]}}\n'
  printf '\x1e{"time":5,"name":"quic:packet_sent","data":{"header":{"packet_type":"1RTT","packet_number":5},"frames":[{"frame_type":"connection_close","error_space":"transport","error":"unknown","error_code":10,"reason":""}]}}\n'
} >"$d8/server/qlog/quiche-server-1.sqlog"
cat >"$d8/server/log.txt" <<'EOF'
[2026-12-15T22:35:15.637216967Z INFO  quiche_server] f18df4851060937892182c6bf8d1b8a789993d47 Connection migrated to ([::]:443, [::ffff:193.167.0.100]:47625)
[2026-12-15T22:35:15.637966082Z ERROR quiche_server] f18df4851060937892182c6bf8d1b8a789993d47 recv failed: InvalidState
[2026-12-15T22:35:16.155868206Z ERROR quiche_server] Packet is not Initial
EOF
python3 -I "$extract" "$tmp/logs8" our-client quiche "$tmp/ev8.json"
expect_rc "the extractor reads a rebinding test with a gap in the response" $? 0
ev="$(python3 -c '
import json,sys
t=json.load(open(sys.argv[1]))["tests"]["rebind-port"]
c=t["connections"][0]
print(t["runner"]["sim_rebindings"], t["runner"]["sim_old_binding_drops"], t["runner"]["peer_no_client_id_for_new_path"], t["runner"]["empty_download_files"])
print(c["new_connection_ids_tx"], c["peer_retired_connection_ids"], c["peer_unfinished_stream_bytes"])
print(c["rx_stream_gaps"])
print([k for k in c if k.startswith("_")])' "$tmp/ev8.json")"
expect "the extractor counts the simulator's moves and its drops to the old address, the peer's log line and the empty download" "$ev" "1 2 1 ['surprised-many-tractor']"
expect "the extractor counts our NEW_CONNECTION_IDs, the peer's retirements and the bytes of the unfinished request" "$ev" "1 0 [23]"
expect "a gap of the response is the bytes sent once in packet 2 before the peer's challenge in packet 4, never received or acknowledged" "$ev" "[{'challenge_after_first_send': True, 'peer_sends': 1, 'peer_sends_after_that_challenge': 0, 'peer_sends_we_received_or_acked': 0, 'range': [10, 30], 'stream_id': 0}]"
expect "the extractor keeps its private working facts out of the evidence" "$ev" "[]"
expect "the extractor reads the peer's own failed receive and the close its qlog shows it sending" "$(python3 -c '
import json,sys
t=json.load(open(sys.argv[1]))["tests"]["rebind-port"]
print(t["peer_recv_failures"], t["peer_sent_closes"])' "$tmp/ev8.json")" "[{'error': 'InvalidState'}] [{'code': 10, 'space': 'transport'}]"

# The committed expectations name each of these failures by a signature the evidence must show.
rb="$here/fixtures/quic-interop-rebind-evidence"
old='{"kind":"peer-old-path-data-never-resent"}'
for t in rebind-port rebind-addr; do
  check_kind "stock quiche, $t: the bytes sent to the old address were never sent again" "$old" our-client "$(cat "$rb/quiche-$t.evidence.json")" Matched
  expect "our-client quiche $t expects the old-path signature" "$(python3 -c 'import json,sys; s=json.load(open(sys.argv[1]))["our-client"]["quiche"][sys.argv[2]]["known-failure"]["signature"]; print(s["kind"] if s["kind"] != "any-of" else sorted(x["kind"] for x in s["signatures"]))' "$here/../../../test-harness/quic-interop/expectations.json" "$t")" "['peer-closed-on-an-address-we-had-left', 'peer-old-path-data-never-resent']"
done
q="$rb/quiche-rebind-port.evidence.json"
check_kind "a resend of the lost bytes after the challenge is another failure" "$old" our-client "$(sed 's/"peer_sends_after_that_challenge": 0/"peer_sends_after_that_challenge": 1/' "$q")" NotMatched
check_kind "a packet we received or acknowledged is our failure to deliver" "$old" our-client "$(sed 's/"peer_sends_we_received_or_acked": 0/"peer_sends_we_received_or_acked": 1/' "$q")" NotMatched
check_kind "a gap with no challenge after its send is not the move" "$old" our-client "$(sed 's/"challenge_after_first_send": true/"challenge_after_first_send": false/' "$q")" NotMatched
check_kind "no datagram dropped by the simulator is not the move" "$old" our-client "$(sed 's/"sim_old_binding_drops": [0-9]*/"sim_old_binding_drops": 0/' "$q")" NotMatched
check_kind "a client that exited is not stuck" "$old" our-client "$(sed 's/"exits": {}/"exits": {"client": 1}/' "$q")" NotMatched
check_kind "a gap the peer's qlog does not explain is not the signature" "$old" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); [g.pop("peer_sends") for g in t["connections"][0]["rx_stream_gaps"]]; print(json.dumps(t))' "$q")" NotMatched
check_kind "a response with no gap is not the signature" "$old" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["connections"][0]["rx_stream_gaps"]=[]; print(json.dumps(t))' "$q")" NotMatched
check_kind "a challenge that reached us and went unanswered on the wire is ours" "$old" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["wire_path_frames"]["our_responses"]=t["wire_path_frames"]["our_responses"][1:]; print(json.dumps(t))' "$q")" NotMatched
check_kind "the signature is about the peer server" "$old" our-server "$(cat "$q")" NotMatched

# Run 49661953276 (commit 330ec7129), the same cell in its other form: the stock server closed the connection itself on a
# packet of ours (its log: InvalidState) and sent that close to the address we had left; our client idled out.
closed='{"kind":"peer-closed-on-an-address-we-had-left","ended_by":"our-idle-timeout","idle_s":30}'
cl="$rb/quiche-rebind-port-closed.evidence.json"
mut() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); exec(sys.argv[2]); print(json.dumps(t))' "$cl" "$1"; }
check_kind "stock quiche, rebind-port: it closed the connection itself and sent the close to the address we had left" "$closed" our-client "$(cat "$cl")" Matched
check_kind "the old-path signature does not match the form where the peer closed" "$old" our-client "$(cat "$cl")" NotMatched
# Run 50608822340 (commit 9ac09a336), rebind-addr: the same close, at the third move.
ca="$rb/quiche-rebind-addr-closed.evidence.json"
check_kind "stock quiche, rebind-addr: it closed the connection itself and sent the close to the address we had left" "$closed" our-client "$(cat "$ca")" Matched
check_kind "the old-path signature does not match the form where the peer closed, rebind-addr" "$old" our-client "$(cat "$ca")" NotMatched
check_kind "a failed receive other than InvalidState in the rebind-addr form is another failure" "$closed" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["peer_recv_failures"][0]["error"]="InvalidFrame"; print(json.dumps(t))' "$ca")" NotMatched
check_kind "a challenge of the rebind-addr form that went unanswered on the wire is ours" "$closed" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["wire_path_frames"]["our_responses"]=t["wire_path_frames"]["our_responses"][1:]; print(json.dumps(t))' "$ca")" NotMatched
check_kind "a rebind-addr probe of ours that came late is ours" "$closed" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["connections"][0]["late_probes"]=1; print(json.dumps(t))' "$ca")" NotMatched
check_kind "a rebind-addr close that reached us is not lost" "$closed" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["connections"][0]["peer_closes"]=[{"code":10}]; print(json.dumps(t))' "$ca")" NotMatched
for t in rebind-port rebind-addr; do
  check_kind "the closed-on-an-old-address signature does not match the old-path form of $t" "$closed" our-client "$(cat "$rb/quiche-$t.evidence.json")" NotMatched
done
check_kind "no failed receive in the peer's log is another failure" "$closed" our-client "$(mut 't["peer_recv_failures"]=[]')" NotMatched
check_kind "two failed receives are not the one the signature names" "$closed" our-client "$(mut 't["peer_recv_failures"]*=2')" NotMatched
check_kind "a packet the peer could not parse may be ours" "$closed" our-client "$(mut 't["peer_recv_failures"][0]["error"]="InvalidFrame"')" NotMatched
check_kind "a close for another reason may be ours" "$closed" our-client "$(mut 't["peer_sent_closes"][0]["code"]=7')" NotMatched
check_kind "a close without the peer's qlog is another failure" "$closed" our-client "$(mut 't["peer_sent_closes"]=[]')" NotMatched
check_kind "a NO_ERROR close is the peer's own timeout, not a complaint" "$closed" our-client "$(mut 't["peer_sent_closes"][0]["code"]=0')" NotMatched
check_kind "an application close is not the transport's" "$closed" our-client "$(mut 't["peer_sent_closes"][0]["space"]="application"')" NotMatched
check_kind "a close that went to the newest address reached us as far as the link goes" "$closed" our-client "$(mut 't["peer_new_destinations"][-1]["last_to"]=True')" NotMatched
check_kind "a new address the peer's first datagram never reached is another failure" "$closed" our-client "$(mut 't["peer_new_destinations"][-1]["first_delivered"]=False')" NotMatched
check_kind "no new address at all is not a move" "$closed" our-client "$(mut 't["peer_new_destinations"]=[]')" NotMatched
check_kind "no datagram dropped for an old address is not the move" "$closed" our-client "$(mut 't["runner"]["sim_old_binding_drops"]=0')" NotMatched
check_kind "no rebinding is not the move" "$closed" our-client "$(mut 't["runner"]["sim_rebindings"]=0')" NotMatched
check_kind "a client that exited 0 is not stuck" "$closed" our-client "$(mut 't["exits"]["client"]=0')" NotMatched
check_kind "a challenge that reached us and went unanswered on the wire is ours" "$closed" our-client "$(mut 't["wire_path_frames"]["our_responses"]=t["wire_path_frames"]["our_responses"][1:]')" NotMatched
check_kind "no wire record of the challenges proves nothing" "$closed" our-client "$(mut 'del t["wire_path_frames"]')" NotMatched
check_kind "a late probe of ours is ours" "$closed" our-client "$(mut 't["connections"][0]["late_probes"]=1')" NotMatched
check_kind "a probe that left out a space is ours" "$closed" our-client "$(mut 't["connections"][0]["probes_missing_a_space"]=1')" NotMatched
check_kind "a connection that sent nothing after its last receipt did not probe" "$closed" our-client "$(mut 't["connections"][0]["tx_after_last_rx"]=0')" NotMatched
check_kind "a close that reached us is not lost" "$closed" our-client "$(mut 't["connections"][0]["peer_closes"]=[{"code":10}]')" NotMatched
check_kind "a datagram of the peer's that reached us unchanged after our last receipt is not silence" "$closed" our-client "$(mut 't["connections"][0]["wire"]["peer_delivered_after_last_rx"]=1')" NotMatched
check_kind "a packet we did not read is ours" "$closed" our-client "$(mut 't["connections"][0]["wire"]["peer_packets_unread"]=1')" NotMatched
check_kind "a peer that sent us nothing after our last receipt did not close" "$closed" our-client "$(mut 't["connections"][0]["wire"]["peer_sent_after_last_rx"]=0')" NotMatched
check_kind "a request that got its whole response is not the failure" "$closed" our-client "$(mut 't["connections"][0]["our_streams_unfinished"]=0')" NotMatched
check_kind "a close of ours is not our idle timeout" "$closed" our-client "$(mut 't["connections"][0]["local_closes"]=[{"code":0}]')" NotMatched
check_kind "a truncated qlog's last event is not the connection's end" "$closed" our-client "$(mut 't["connections"][0]["qlog_end"]="truncated"')" NotMatched
check_kind "an idle timeout shorter than the signature's is another ending" "$closed" our-client "$(mut 't["connections"][0]["end_ms"]=20000')" NotMatched
check_kind "the signature is about the peer server (closed)" "$closed" our-server "$(cat "$cl")" NotMatched

noid='{"kind":"peer-no-spare-client-id-for-new-path"}'
for t in rebind-port rebind-addr; do
  check_kind "nginx, $t: its second move found no client id and it reset the connection" "$noid" our-client "$(cat "$rb/nginx-$t.evidence.json")" Matched
  expect "our-client nginx $t expects the no-spare-id signature" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["our-client"]["nginx"][sys.argv[2]]["known-failure"]["signature"]["signatures"][0]["kind"])' "$here/../../../test-harness/quic-interop/expectations.json" "$t")" "peer-no-spare-client-id-for-new-path"
done
n="$rb/nginx-rebind-port.evidence.json"
check_kind "an id the peer retired is a slot it gave back" "$noid" our-client "$(sed 's/"peer_retired_connection_ids": 0/"peer_retired_connection_ids": 1/' "$n")" NotMatched
check_kind "an id we did not issue is ours" "$noid" our-client "$(sed 's/"new_connection_ids_tx": 1/"new_connection_ids_tx": 0/' "$n")" NotMatched
check_kind "a failure without the peer's own log line is another failure" "$noid" our-client "$(sed 's/"peer_no_client_id_for_new_path": 1,//' "$n")" NotMatched
check_kind "a connection that did not end in a reset is another failure" "$noid" our-client "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["connections"][0]["peer_stateless_resets"]["datagrams"]=0; print(json.dumps(t))' "$n")" NotMatched
quiet="$rb/nginx-rebind-port-silent.evidence.json"
qmut() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); c=t["connections"][0]; exec(sys.argv[2]); print(json.dumps(t))' "$quiet" "$1"; }
check_kind "nginx, rebind-port: no client id and silence until our idle timeout, every probe of ours on time" "$noid" our-client "$(cat "$quiet")" Matched
check_kind "silence after a late probe of ours is ours" "$noid" our-client "$(qmut 'c["late_probes"]=1')" NotMatched
check_kind "silence we did not probe into is ours" "$noid" our-client "$(qmut 'c["tx_after_last_rx"]=0')" NotMatched
check_kind "a peer that still sent is not silent" "$noid" our-client "$(qmut 'c["wire"]["peer_sent_after_last_rx"]=1')" NotMatched
check_kind "a packet of the peer's we did not read is not silence" "$noid" our-client "$(qmut 'c["wire"]["peer_packets_unread"]=1')" NotMatched
check_kind "silence that ended before our idle timeout is another ending" "$noid" our-client "$(qmut 'c["end_ms"]=20000')" NotMatched
check_kind "silence without the peer's own log line is another failure" "$noid" our-client "$(qmut 't["runner"].pop("peer_no_client_id_for_new_path")')" NotMatched
check_kind "a client that exited 0 is not the signature" "$noid" our-client "$(sed 's/"client": 1/"client": 0/' "$n")" NotMatched
check_kind "a challenge of the peer's we did not answer is ours" "$noid" our-client "$(sed 's/"path_challenges_rx": 0/"path_challenges_rx": 1/' "$n")" NotMatched
check_kind "the signature is about the peer server" "$noid" our-server "$(cat "$n")" NotMatched

expired='{"kind":"peer-path-validation-expired-before-our-next-move"}'
x="$rb/nginx-rebind-port-expired.evidence.json"
xmut() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); c=t["connections"][0]; exec(sys.argv[2]); print(json.dumps(t))' "$x" "$1"; }
check_kind "nginx, rebind-port: its own 7 s of path validation ended before our probe from the next address, no log line, same reset" "$expired" our-client "$(cat "$x")" Matched
expect "our-client nginx rebind-port also expects the expired-validation signature" "$(python3 -c 'import json,sys; print([s["kind"] for s in json.load(open(sys.argv[1]))["our-client"]["nginx"]["rebind-port"]["known-failure"]["signature"]["signatures"]])' "$here/../../../test-harness/quic-interop/expectations.json")" "['peer-no-spare-client-id-for-new-path', 'peer-path-validation-expired-before-our-next-move', 'peer-stayed-at-the-address-we-left-during-the-handshake']"
check_kind "a reset before the peer's 7 s are up is not this signature" "$expired" our-client "$(xmut 't["peer_new_destinations"][0]["reset_after_s"]=6.99')" NotMatched
check_kind "no reset at all is not this signature" "$expired" our-client "$(xmut 'del t["peer_new_destinations"][0]["reset_after_s"]')" NotMatched
check_kind "evidence without the reset time (the earlier format) proves nothing" "$expired" our-client "$(cat "$rb/nginx-rebind-port.evidence.json")" NotMatched
check_kind "a connection that did not end in a reset is another failure (expired)" "$expired" our-client "$(xmut 'c["peer_stateless_resets"]["datagrams"]=0')" NotMatched
check_kind "an id the peer retired is a slot it gave back (expired)" "$expired" our-client "$(xmut 'c["peer_retired_connection_ids"]=1')" NotMatched
check_kind "a challenge of the peer's we did not answer is ours (expired)" "$expired" our-client "$(xmut 'c["path_challenges_rx"]=1')" NotMatched
check_kind "a challenge that reached us and went unanswered on the wire is ours (expired)" "$expired" our-client "$(xmut 't["wire_path_frames"]["challenges_reached_us"]=["00"]')" NotMatched
check_kind "an id we did not issue is ours (expired)" "$expired" our-client "$(xmut 'c["new_connection_ids_tx"]=0')" NotMatched
check_kind "a client that exited 0 is not the signature (expired)" "$expired" our-client "$(xmut 't["exits"]["client"]=0')" NotMatched
check_kind "a peer whose last datagram went elsewhere is another failure (expired)" "$expired" our-client "$(xmut 't["peer_new_destinations"][-1]["last_to"]=False')" NotMatched
check_kind "one new address only is not two moves (expired)" "$expired" our-client "$(xmut 't["peer_new_destinations"]=t["peer_new_destinations"][:1]')" NotMatched
check_kind "the expired-validation signature is about the peer server" "$expired" our-server "$(cat "$x")" NotMatched

before='{"kind":"peer-rebound-before-our-handshake-ended"}'
ne="$rb/neqo-rebind-addr.evidence.json"
check_kind "neqo: the client moved at 1 s, inside the handshake; we answered only the first address" "$before" our-server "$(cat "$ne")" Matched
check_kind "the retry, whose handshake ended before the move, is not the signature" "$before" our-server "$(cat "$rb/neqo-rebind-addr-passed.evidence.json")" NotMatched
check_kind "a handshake we confirmed is not the signature" "$before" our-server "$(sed 's/"fin_sent_streams": 0/"fin_sent_streams": 0, "handshake_done_sent_ms": 40/' "$ne")" NotMatched
check_kind "an answer to the new address is not the pinned server" "$before" our-server "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["our_destinations"].append(t["peer_source_addresses"][1]); print(json.dumps(t))' "$ne")" NotMatched
check_kind "a client that never moved is not the signature" "$before" our-server "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["peer_source_addresses"]=t["peer_source_addresses"][:1]; print(json.dumps(t))' "$ne")" NotMatched
check_kind "no move by the simulator is not the signature" "$before" our-server "$(sed 's/"sim_rebindings": [0-9]*/"sim_rebindings": 0/' "$ne")" NotMatched
check_kind "a close with an error is not the signature" "$before" our-server "$(python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); t["connections"][0]["local_closes"]=[{"space":"transport","code":10}]; print(json.dumps(t))' "$ne")" NotMatched
check_kind "the signature is about the peer client" "$before" our-client "$(cat "$ne")" NotMatched
expect "our-server neqo rebind-addr expects the rebound-during-handshake signature" "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["our-server"]["neqo"]["rebind-addr"]["flaky"]["signature"]["kind"])' "$here/../../../test-harness/quic-interop/expectations.json")" "peer-rebound-before-our-handshake-ended"

stayed='{"kind":"peer-stayed-at-the-address-we-left-during-the-handshake"}'
ng="$here/fixtures/quic-interop-rebind-nginx/moved-during-the-handshake.evidence.json"
nmut() { python3 -c 'import json,sys; t=json.load(open(sys.argv[1])); c=t["connections"][0]; exec(sys.argv[2]); print(json.dumps(t))' "$ng" "$1"; }
check_kind "nginx: we were moved inside the handshake, it went on at the old port" "$stayed" our-client "$(cat "$ng")" Matched
check_kind "a server that acknowledged our Handshake packets is not the signature" "$stayed" our-client "$(nmut 'c["rx_handshake_acks"]=1')" NotMatched
check_kind "a handshake the server ended is not the signature" "$stayed" our-client "$(nmut 'c["handshake_done_rx_ms"]=300.0')" NotMatched
check_kind "a server that followed us is not the signature" "$stayed" our-client "$(nmut 't["peer_new_destinations"]=[{"to":"a"}]')" NotMatched
check_kind "a datagram of the server that reached us is not the signature" "$stayed" our-client "$(nmut 'c["wire"]["peer_delivered_after_last_rx"]=1')" NotMatched
check_kind "a server that fell silent is not the signature" "$stayed" our-client "$(nmut 'c["wire"]["peer_sent_after_last_rx"]=0')" NotMatched
check_kind "a client of ours that sent its flight once is not the signature" "$stayed" our-client "$(nmut 'c["tx_crypto"]=1')" NotMatched
check_kind "a close of ours is not the signature" "$stayed" our-client "$(nmut 'c["local_closes"]=[{"space":"transport","code":10}]')" NotMatched
check_kind "no move by the simulator is not the signature" "$stayed" our-client "$(nmut 't["runner"]["sim_rebindings"]=0')" NotMatched
check_kind "the signature is about the peer server" "$stayed" our-server "$(cat "$ng")" NotMatched

echo "quic-interop-gate: $pass passed, $fail failed"
[ "$fail" -eq 0 ]

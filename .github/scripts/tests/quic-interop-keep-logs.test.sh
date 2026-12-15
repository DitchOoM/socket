#!/usr/bin/env bash
#
# Tests for quic-interop-keep-logs.py: a test that failed, or whose result differs from expectations.json, has its log
# directory packed (the retry's with it); a test that passed as expected keeps nothing; a pack over the cap is cut loudly
# with the cut listed in CUT.txt; a disk with too little free space writes nothing and says so.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../quic-interop-keep-logs.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0

expect() { # <name> <output> <text that must appear>
  if grep -qF -- "$3" <<<"$2"; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s: missing\n    %s\n  in:\n%s\n' "$1" "$3" "$2"; fi
}
expect_absent() { # <name> <output> <text that must not appear>
  if grep -qF -- "$3" <<<"$2"; then fail=$((fail + 1)); printf 'FAIL %s: unexpected\n    %s\n  in:\n%s\n' "$1" "$3" "$2"; else pass=$((pass + 1)); fi
}

cat >"$tmp/exp.json" <<'JSON'
{
  "our-server": {"peer": {"handshake": "pass", "transfer": "pass", "zerortt": {"known-failure": "no ticket"}, "retry": "unsupported", "rebind-addr": "pass", "keyupdate": {"flaky": "sometimes"}}}
}
JSON
mkdir -p "$tmp/results" "$tmp/logs/logs/ditchoom_peer" "$tmp/logs/logs-retry/ditchoom_peer"
# handshake passes as expected; transfer and rebind-addr fail though expected to pass; zerortt fails as expected (a known failure);
# retry stays unsupported; keyupdate is flaky and passed; "unlisted" passed with no expectation.
cat >"$tmp/results/our-server__peer.json" <<'JSON'
{"tests":{"H":{"name":"handshake"},"DC":{"name":"transfer"},"Z":{"name":"zerortt"},"S":{"name":"retry"},"BA":{"name":"rebind-addr"},"U":{"name":"keyupdate"},"X":{"name":"unlisted"}},
 "results":[[{"abbr":"H","result":"succeeded"},{"abbr":"DC","result":"failed"},{"abbr":"Z","result":"failed"},{"abbr":"S","result":"unsupported"},{"abbr":"BA","result":"failed"},{"abbr":"U","result":"succeeded"},{"abbr":"X","result":"succeeded"}]]}
JSON
for t in handshake transfer zerortt retry rebind-addr keyupdate unlisted; do
  d="$tmp/logs/logs/ditchoom_peer/$t"
  mkdir -p "$d/server/qlog" "$d/client" "$d/sim"
  echo "output of $t" >"$d/output.txt"
  echo "{}" >"$d/server/qlog/a.sqlog"
  echo "KEYS" >"$d/server/keys.log"
  head -c 3000 /dev/zero >"$d/sim/trace_node_left.pcap"
done
mkdir -p "$tmp/logs/logs-retry/ditchoom_peer/transfer"
echo "retry output" >"$tmp/logs/logs-retry/ditchoom_peer/transfer/output.txt"

out=$(python3 -I "$script" "$tmp/exp.json" "$tmp/results" "$tmp/logs" "$tmp/kept" --direction=our-server --peer=peer 2>&1)
expect "a failed test is kept" "$out" "KEEP-LOGS: our-server peer transfer is failed (expected pass)"
expect "a known failure is kept" "$out" "KEEP-LOGS: our-server peer zerortt is failed (expected known-failure)"
expect "a test the expectations lack is kept" "$out" "KEEP-LOGS: our-server peer unlisted is succeeded (expected absent)"
expect "a failed rebind-addr is kept" "$out" "our-server peer rebind-addr is failed (expected pass)"
expect_absent "a test that passed as expected keeps nothing" "$out" "peer handshake"
expect_absent "an unsupported test as expected keeps nothing" "$out" "peer retry"
expect_absent "a flaky test that passed keeps nothing" "$out" "peer keyupdate"
packs=$(cd "$tmp/kept/our-server__peer" && ls | tr '\n' ' ')
expect "only the differing tests have a pack" "$packs" "rebind-addr.tar.gz transfer.tar.gz unlisted.tar.gz zerortt.tar.gz"
members=$(tar -tzf "$tmp/kept/our-server__peer/transfer.tar.gz" | sort | tr '\n' ' ')
expect "a pack holds the server's qlog and key log, the capture and the output" "$members" "logs/server/keys.log"
expect "a pack holds the runner's output" "$members" "logs/output.txt"
expect "a pack holds the capture" "$members" "logs/sim/trace_node_left.pcap"
expect "the retry's directory is in the pack" "$members" "logs-retry/output.txt"
expect "a pack holds the qlog" "$members" "logs/server/qlog/a.sqlog"

# The cap: 1 MiB of capture with a cap of 1 MiB leaves the capture cut, the text whole, and CUT.txt naming it.
head -c 3145728 /dev/zero >"$tmp/logs/logs/ditchoom_peer/transfer/sim/trace_node_left.pcap"
rm -rf "$tmp/kept"
out=$(python3 -I "$script" "$tmp/exp.json" "$tmp/results" "$tmp/logs" "$tmp/kept" --peer=peer --cap-mib=1 2>&1)
expect "a cut is said loudly" "$out" "KEEP-LOGS CUT: our-server peer transfer: logs/sim/trace_node_left.pcap"
cut=$(tar -xzOf "$tmp/kept/our-server__peer/transfer.tar.gz" CUT.txt)
expect "CUT.txt names the capture" "$cut" "logs/sim/trace_node_left.pcap: kept"
size=$(tar -xzOf "$tmp/kept/our-server__peer/transfer.tar.gz" logs/sim/trace_node_left.pcap | wc -c | tr -d ' ')
[ "$size" -lt 1048576 ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL the capture is cut under the cap (got $size)"; }
expect "the text log is whole" "$(tar -xzOf "$tmp/kept/our-server__peer/transfer.tar.gz" logs/output.txt)" "output of transfer"

# The free-space guard: demanding more than any disk has writes nothing.
rm -rf "$tmp/kept"
out=$(python3 -I "$script" "$tmp/exp.json" "$tmp/results" "$tmp/logs" "$tmp/kept" --peer=peer --min-free-mib=999999999 2>&1)
expect "a full disk is said loudly" "$out" "KEEP-LOGS SKIPPED: our-server peer transfer"
[ -z "$(find "$tmp/kept" -name '*.tar.gz' 2>/dev/null)" ] && pass=$((pass + 1)) || { fail=$((fail + 1)); echo "FAIL a pack was written with no room"; }

# A failed test the runner left no logs for is said, not skipped silently.
rm -rf "$tmp/logs/logs/ditchoom_peer/rebind-addr" "$tmp/kept"
out=$(python3 -I "$script" "$tmp/exp.json" "$tmp/results" "$tmp/logs" "$tmp/kept" --peer=peer 2>&1)
expect "missing logs are said" "$out" "rebind-addr is failed (expected pass) and the runner left no logs"

echo "quic-interop-keep-logs: $pass passed, $fail failed"
[ "$fail" -eq 0 ]

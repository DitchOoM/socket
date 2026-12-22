#!/usr/bin/env bash
#
# Tests for interop-to-sim.py against a trimmed cell under fixtures/interop-to-sim/: two connections of the handshakeloss cell of
# a real interop run, both simulator captures (pcapng) cut to those two flows, and the runner's result file. No network is
# used: `gh` is replaced by a stub that fails, so any call to it fails the test. The datagrams are read from the captures: a
# datagram that left one side and did not arrive on the other is dropped, one that arrived as sent is delivered with the delay
# the two timestamps show, one that arrived with changed bytes is corrupted (made here by flipping a byte of a capture); the
# schedule is plain text in the documented format; converting twice gives the same bytes; a rebind cell and a cell with no
# capture are refused with a reason; the runner's verdict goes in the header; --install writes the resource and the test.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../interop-to-sim.py"
fx="$here/fixtures/interop-to-sim"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
has() { grep -qF -- "$2" "$1"; }

mkdir -p "$tmp/bin"
printf '#!/bin/sh\necho "gh must not be called" >&2\nexit 99\n' >"$tmp/bin/gh"
chmod +x "$tmp/bin/gh"
conv() { PATH="$tmp/bin:$PATH" python3 -I "$script" --text-only "$@"; }

conv "$fx/cell" our-server/quiche/handshakeloss --results "$fx/results" --out "$tmp/a.isched" >"$tmp/out" 2>&1
check "a cell converts" $?
[ "$(head -1 "$tmp/a.isched")" = "interop-sim-schedule 1" ]; check "the first line names the format and its version" $?
has "$tmp/a.isched" "cell our-server/quiche/handshakeloss runner-result=failed"; check "the runner's verdict is in the header" $?
has "$tmp/a.isched" "ours server"; check "our end is the server for an our-server cell" $?
has "$tmp/a.isched" "connections 2"; check "the two flows are two connections" $?
has "$tmp/a.isched" "connection 1 datagrams=13 delivered=9 dropped=4 corrupted=0 unmatched-arrivals=0"; check "the first connection's counts are read from the captures" $?
has "$tmp/a.isched" "d c2s 3 t=143075 size=1200 shape=I dropped"; check "a datagram seen leaving and never arriving is dropped" $?
has "$tmp/a.isched" "d c2s 1 t=0 size=1200 shape=I delivered at=16196"; check "a delivered datagram carries its arrival time on the shared clock" $?
has "$tmp/a.isched" "d c2s 6 t=393572 size=1350 shape=I,H,1 delivered at=409899"; check "coalesced packets are named in order" $?
has "$tmp/a.isched" "d s2c 4 t=412510 size=445 shape=1 dropped"; check "the server's datagrams are matched in their own direction" $?
has "$tmp/out" "2 connection(s), 24 datagram(s): 5 dropped, 0 corrupted; runner result: failed"; check "the summary line says what was found" $?
grep -qE '[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+|193\.167|:443' "$tmp/a.isched"; [ $? -ne 0 ]; check "no address or port is written" $?

conv "$fx/cell" our-server/quiche/handshakeloss --results "$fx/results" --out "$tmp/b.isched" >/dev/null 2>&1
cmp -s "$tmp/a.isched" "$tmp/b.isched"; check "converting twice gives the same bytes" $?

# a datagram that arrives with a byte changed is corrupted, not dropped: flip byte 100 of the first frame's payload in the right capture
# (section header 28 + interface description 20 + enhanced packet block header 28 + Ethernet 14 + IPv4 20 + UDP 8 bytes before it)
cp -R "$fx/cell" "$tmp/damaged"
python3 -I - "$tmp/damaged/sim/trace_node_right.pcap" <<'PY'
import sys
p = sys.argv[1]
b = bytearray(open(p, "rb").read())
b[28 + 20 + 28 + 14 + 20 + 8 + 100] ^= 0xFF
open(p, "wb").write(b)
PY
conv "$tmp/damaged" our-server/quiche/handshakeloss --results "$fx/results" --out "$tmp/c.isched" >"$tmp/out" 2>&1
has "$tmp/c.isched" "corrupted at="; check "a datagram that arrived with a changed byte is corrupted" $?
has "$tmp/c.isched" "first=100 bytes=1"; check "the first changed byte and the count are recorded" $?
has "$tmp/out" "1 corrupted"; check "the summary counts it" $?

conv "$fx/cell" our-server/quiche/rebind-port --results "$fx/results" --out "$tmp/d.isched" >"$tmp/out" 2>&1
[ $? -eq 2 ]; check "a rebind cell is refused with exit 2" $?
has "$tmp/out" "a rebind spreads one connection over several flows"; check "the refusal says why" $?

mkdir -p "$tmp/empty"
conv "$tmp/empty" our-client/quiche/handshakeloss --out "$tmp/e.isched" >"$tmp/out" 2>&1
[ $? -eq 2 ]; check "a cell with no capture is refused with exit 2" $?
has "$tmp/out" "kept no capture of the simulated link"; check "the refusal names the missing capture" $?

conv "$fx/cell" our-client/quiche/handshakeloss --out "$tmp/f.isched" >/dev/null 2>&1
has "$tmp/f.isched" "ours client"; check "an our-client cell is ours-client" $?
has "$tmp/f.isched" "runner-result=unknown"; check "no results file gives an unknown verdict, not a guess" $?

# the recording is the converter's, never this script's: --text-only writes the schedule text and no .rec, and --install refuses it
[ ! -e "$tmp/a.rec" ]; check "text-only writes no recording" $?
conv "$fx/cell" our-server/quiche/handshakeloss --results "$fx/results" --out "$tmp/g.isched" --install >"$tmp/out" 2>&1
[ $? -eq 2 ]; check "--install with --text-only is refused with exit 2" $?
has "$tmp/out" "--install needs the recording"; check "the refusal says why" $?

conv 12345 bogus >"$tmp/out" 2>&1
[ $? -ne 0 ]; check "a run id needs a three-part cell" $?

# no host names or personal data in the fixtures or the schedule: only the simulator's private addresses are in the captures
grep -qiE '/Users/|\.local|@[a-z]+\.' "$tmp/a.isched" "$fx/results/our-server__quiche.json"; [ $? -ne 0 ]; check "no host name or user path in the outputs or the results fixture" $?

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]

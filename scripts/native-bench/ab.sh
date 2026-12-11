#!/usr/bin/env bash
# Interleaved A/B rounds of two knbench executables. One process per benchmark per side per round (fresh heap and collector),
# the order of the two sides alternating every round, the machine's load recorded before every run.
#
#   scripts/native-bench/ab.sh --a <kexe> --b <kexe> --out <dir> [--rounds 8] [--bench a,b|all] [--cert-dir <dir>]
#                              [--host <ssh alias>] [--cpuset 4-11] [--warmup-ms 3000] [--iterations 5] [--iteration-ms 1000]
#
# With --host the executables run on that box over ssh (they are copied to ~/knb/run first, with the certificates), and
# --cpuset pins them with taskset. Raw results: <dir>/runs.jsonl (one line per process: round, side, load, the KNB-JSON);
# the summary table: <dir>/summary.md (scripts/native-bench/summary.py). Rounds already in runs.jsonl are skipped, so a
# stopped run continues where it ended.
set -euo pipefail
rounds=8; bench=all; host=""; cpuset=""; warm=3000; iters=5; itms=1000
repo="$(cd "$(dirname "$0")/../.." && pwd)"; certs="$repo/quic-quiche/testcerts"
while [ $# -gt 0 ]; do
  case "$1" in
    --a) A="$2";; --b) B="$2";; --out) out="$2";; --rounds) rounds="$2";; --bench) bench="$2";;
    --cert-dir) certs="$2";; --host) host="$2";; --cpuset) cpuset="$2";;
    --warmup-ms) warm="$2";; --iterations) iters="$2";; --iteration-ms) itms="$2";;
    *) echo "ab: unknown option $1" >&2; exit 2;;
  esac
  shift 2
done
: "${A:?--a}" "${B:?--b}" "${out:?--out}"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
runs="$out/runs.jsonl"; touch "$runs"
if [ -n "$host" ]; then
  ssh "$host" "mkdir -p ~/knb/run/certs"
  scp -q "$A" "$host:knb/run/a.kexe"; scp -q "$B" "$host:knb/run/b.kexe"
  scp -q "$certs/cert.crt" "$certs/cert.key" "$host:knb/run/certs/"
  bin_a='$HOME/knb/run/a.kexe'; bin_b='$HOME/knb/run/b.kexe'; cd_='$HOME/knb/run/certs'
else
  bin_a="$A"; bin_b="$B"; cd_="$certs"
fi
# The benchmark names come from the executable itself.
if [ "$bench" = all ]; then
  if [ -n "$host" ]; then names=$(ssh "$host" "$bin_a --list"); else names=$("$A" --list); fi
else names=$(echo "$bench" | tr ',' ' '); fi
load() { if [ -n "$host" ]; then ssh "$host" 'cut -d" " -f1-3 /proc/loadavg'; else uptime | sed 's/.*load averages*: //; s/,//g'; fi; }
run_one() { # round side bin name
  local r="$1" side="$2" bin="$3" name="$4" l line pin=""
  [ -n "$cpuset" ] && pin="taskset -c $cpuset"
  l="$(load)"
  local cmd="$pin $bin --bench $name --cert-dir $cd_ --warmup-ms $warm --iterations $iters --iteration-ms $itms"
  if [ -n "$host" ]; then line=$(ssh "$host" "$cmd" 2>&1 | grep '^KNB-JSON ' || true); else line=$(eval "$cmd" 2>&1 | grep '^KNB-JSON ' || true); fi
  [ -n "$line" ] || { echo "ab: round $r $side $name produced no result" >&2; return 1; }
  printf '{"round":%s,"side":"%s","load":"%s","result":%s}\n' "$r" "$side" "$l" "${line#KNB-JSON }" >> "$runs"
}
for ((r = 1; r <= rounds; r++)); do
  for name in $names; do
    if grep -q "\"round\":$r,\"side\":\"b\".*\"benchmark\":\"$name\"" "$runs" && grep -q "\"round\":$r,\"side\":\"a\".*\"benchmark\":\"$name\"" "$runs"; then continue; fi
    if ((r % 2)); then first=a; second=b; else first=b; second=a; fi
    for side in $first $second; do
      if [ $side = a ]; then run_one "$r" a "$bin_a" "$name"; else run_one "$r" b "$bin_b" "$name"; fi
    done
  done
  echo "round $r/$rounds done $(date +%H:%M:%S) load $(load)"
done
python3 -I "$repo/scripts/native-bench/summary.py" "$runs" > "$out/summary.md"
cat "$out/summary.md"

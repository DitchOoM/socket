#!/bin/bash
# Interleaved A/B rounds on the Apple host: copy (A) then nocopy (B) for each size and test, ROUNDS times, one JSON line per run.
# usage: run_ab.sh <nocopy_ab binary> <out.jsonl> [rounds]
bin=$1; out=$2; rounds=${3:-7}
: > "$out"
bulk_count() { case $1 in 64) echo 400000;; 1024) echo 150000;; 65536) echo 4000;; 1048576) echo 300;; esac; }
rt_count()   { case $1 in 64) echo 20000;; 1024) echo 20000;; 65536) echo 5000;; 1048576) echo 1000;; esac; }
for r in $(seq 1 "$rounds"); do
  echo "# round $r load: $(uptime | sed 's/.*load averages*: //')" >> "$out"
  for size in 64 1024 65536 1048576; do
    for arm in copy nocopy; do
      echo "round=$r $(timeout 300 "$bin" run $arm bulk $size $(bulk_count $size) 2>&1 | tail -1)" >> "$out"
    done
    for arm in copy nocopy; do
      echo "round=$r $(timeout 300 "$bin" run $arm rt $size $(rt_count $size) 2>&1 | tail -1)" >> "$out"
    done
  done
done
# integrity rounds: poison in the destructor, a tiny pool (4) so every buffer is reused constantly
for r in 1 2 3; do
  for size in 64 1024 65536 1048576; do
    echo "integrity=$r $(timeout 300 "$bin" run nocopy bulk $size $(bulk_count $size) poison 4 2>&1 | tail -1)" >> "$out"
    echo "integrity=$r $(timeout 300 "$bin" run nocopy rt $size $(rt_count $size) poison 4 2>&1 | tail -1)" >> "$out"
  done
done
echo DONE >> "$out"

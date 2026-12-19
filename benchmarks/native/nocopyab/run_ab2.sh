#!/bin/bash
# v2: interleaved rounds over all arms (arm order rotates per round), then receive-side, memcpy, latency and integrity runs. One JSON line per run.
# usage: run_ab2.sh <nocopy_ab binary> <out.jsonl> [rounds]
bin=$1; out=$2; rounds=${3:-7}
: > "$out"
bulk_count() { case $1 in 64) echo 400000;; 1024) echo 150000;; 65536) echo 4000;; 1048576) echo 300;; esac; }
rt_count()   { case $1 in 64) echo 20000;; 1024) echo 20000;; 65536) echo 5000;; 1048576) echo 1000;; esac; }
arms=(copy copysq a bq bc slab free)
for r in $(seq 1 "$rounds"); do
  echo "# round $r load: $(uptime | sed 's/.*load averages*: //')" >> "$out"
  for size in 64 1024 65536 1048576; do
    for mode in bulk rt; do
      if [ $mode = bulk ]; then n=$(bulk_count $size); else n=$(rt_count $size); fi
      for k in $(seq 0 6); do
        arm=${arms[$(( (k + r) % 7 ))]}
        echo "round=$r $(NCRX=apply timeout 300 "$bin" run $arm $mode $size $n 2>&1 | tail -1)" >> "$out"
      done
    done
  done
  # receive side: same copy-arm sender, receiver variants
  for size in 64 1024 65536 1048576; do
    for rx in full apply memcpy; do
      echo "rxround=$r $(NCRX=$rx timeout 300 "$bin" run copy bulk $size $(bulk_count $size) 2>&1 | tail -1)" >> "$out"
    done
  done
  for size in 64 1024 65536 1048576; do echo "memcpy=$r $("$bin" memcpy $size)" >> "$out"; done
done
# destructor latency, separate runs (timestamps only here)
for size in 64 1024 65536 1048576; do for arm in bq bc slab; do
  echo "lat=1 $(NCLAT=1 NCRX=apply timeout 300 "$bin" run $arm bulk $size $(bulk_count $size) 2>&1 | tail -1)" >> "$out"
done; done
# integrity: 0xDD overwrite in the destructor, tiny pool (4 buffers; 2 slabs), full byte check at both ends
for r in 1 2; do
  for size in 64 1024 65536 1048576; do
    for arm in a bq bc slab free; do
      u=4; [ $arm = slab ] && u=2
      echo "integrity=$r $(NCRX=full timeout 300 "$bin" run $arm bulk $size $(bulk_count $size) poison $u 2>&1 | tail -1)" >> "$out"
      echo "integrity=$r $(NCRX=full timeout 300 "$bin" run $arm rt $size $(rt_count $size) poison $u 2>&1 | tail -1)" >> "$out"
    done
  done
done
echo DONE >> "$out"

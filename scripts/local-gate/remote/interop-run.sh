#!/usr/bin/env bash
# Runs on the Linux docker host (sent over ssh by lane-interop.sh): runs the requested cells inside runner containers. Our endpoint
# image ditchoom-gate-interop:local is already on this host (interop-build.sh built it here or lane-interop.sh streamed it from the
# build host), and so is the runner image ditchoom-gate-runner:current. Needs docker and python3 only. Everything it writes is
# under ~/ditchoom-gate (the checkout, the image caches, the results); the images are tagged ditchoom-gate-*; every container it
# starts carries the label ditchoom-gate-run=<this run's id> and is removed at the end by that label; no package or kernel module
# is installed or loaded on the host.
#
#   interop-run.sh <source archive> <out dir> <tests or -> <cell> [<cell> ...]     cell = our-client:<peer> | our-server:<peer>
#
# GATE_INTEROP_PARALLEL=1 (default): one runner container runs the cells one after another against this host's docker daemon. The
# runner's containers and networks have fixed names and subnets, so two cells cannot overlap on one daemon.
#
# GATE_INTEROP_PARALLEL=N (N > 1): N jobs at once, each on a docker daemon of its own. A slot is a privileged docker:28-dind
# container (the daemon CI's runners have) with its own network namespace, so every slot has the runner's fixed names and subnets
# to itself and the images, which hard-code those addresses, run unchanged. A runner container per job talks to its slot's daemon
# through a socket and shares the slot's /tmp with it (the runner hands /tmp paths to its daemon). A job is a part of a cell, as
# a CI shard is (interop-cells.sh): the tests that do not depend on timing run in the parallel phase, N jobs at a time, each slot
# on cpus of its own; GATE_INTEROP_SERIAL_TESTS (default: goodput, longrtt, blackhole, the loss and corruption tests and the
# rebind tests; `-` for none) run after it, one job at a time on a daemon of their own with every cpu, as the serial run does.
# The jobs' results are merged into one set per cell by the judge's own `quic-interop-gate.py merge`, the one CI uses for its
# shards. GATE_INTEROP_SLOT_CPUS (default: the host's cpus divided by N+1) is the cpus of each slot of the parallel phase.
# What a slot's daemon cached (its images) is kept between runs in the volume ditchoom-gate-dind-<slot>; GATE_INTEROP_CLEAN_IMAGES=1
# removes the volumes this run made.
set -euo pipefail
archive=$1 out=$2 tests=$3
shift 3
cells="$*"
lane_tests=""
[ "$tests" = - ] || lane_tests=$tests
base=$HOME/ditchoom-gate
runid=${GATE_INTEROP_RUNID:-$$}
wt=$base/interop-run-wt-$runid
lg=${GATE_LG_REMOTE:-$base/in/lg-remote}
work=/tmp/ditchoom-gate-interop-$$
pdir=$base/interop-par-$runid
par=${GATE_INTEROP_PARALLEL:-1}
min_free_gb=${GATE_INTEROP_MIN_FREE_GB:-10}
imgs_before=$(mktemp)
docker images -q --no-trunc | sort -u > "$imgs_before"
name=ditchoom-gate-runner-$runid
label="ditchoom-gate-run=$runid"
dind_image=${GATE_INTEROP_DIND_IMAGE:-docker:28-dind}
made_volumes=()
cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  # The containers this run started (the runners of its jobs, the daemons of its slots), by this run's label.
  docker ps -aq --filter "label=$label" | xargs -r docker rm -f >/dev/null 2>&1 || true
  # Files the runner container wrote as root: removed from a container, since the host user cannot.
  [ -d "$work" ] && docker run --rm -v "$work:$work" ubuntu:24.04 rm -rf "$work" >/dev/null 2>&1 || true
  rm -rf "$work" 2>/dev/null || true
  if [ -d "$pdir" ]; then
    docker run --rm -v "$pdir:$pdir" ubuntu:24.04 rm -rf "$pdir" >/dev/null 2>&1 || true
    rm -rf "$pdir" 2>/dev/null || true
  fi
  rm -rf "$wt" 2>/dev/null || true
  if [ "$par" -le 1 ]; then
    # Containers and networks the runner's compose project (named after its directory, "runner") left behind on this daemon.
    docker ps -aq --filter "label=com.docker.compose.project=runner" | xargs -r docker rm -f >/dev/null 2>&1 || true
    docker network ls -q --filter "label=com.docker.compose.project=runner" | xargs -r docker network rm >/dev/null 2>&1 || true
  fi
  # GATE_INTEROP_CLEAN_IMAGES=1: the images this run added (never one that was here before) are removed, for a shared host.
  if [ "${GATE_INTEROP_CLEAN_IMAGES:-0}" = 1 ]; then
    docker images -q --no-trunc | sort -u | comm -13 "$imgs_before" - | xargs -r docker rmi -f >/dev/null 2>&1 || true
    docker rmi -f ditchoom-gate-interop:local >/dev/null 2>&1 || true
    for v in "${made_volumes[@]:-}"; do [ -z "$v" ] || docker volume rm "$v" >/dev/null 2>&1 || true; done
  fi
  rm -f "$imgs_before" 2>/dev/null || true
}
trap cleanup EXIT
mkdir -p "$out" "$work" "$base"
free_gb=$(df -P --block-size=1G "$base" | awk 'NR==2 {print $4}')
if [ "$free_gb" -lt "$min_free_gb" ]; then echo "only ${free_gb} GB free under $base (need $min_free_gb): not running"; exit 3; fi
rm -rf "$wt"; mkdir -p "$wt"
tar xzf "$archive" -C "$wt"
cd "$wt"
IMAGE=ditchoom-gate-interop:local
docker image inspect "$IMAGE" >/dev/null 2>&1 || { echo "the endpoint image $IMAGE is not on this host"; exit 4; }

tag=ditchoom-gate-runner:current
docker image inspect "$tag" >/dev/null 2>&1 || { echo "the runner image $tag is not on this host"; exit 4; }

echo "== cells: $cells"
if [ "$par" -le 1 ]; then
  # The runner makes its www, certs and download directories with tempfile(dir="/tmp") and hands the paths to docker, so the host's
  # /tmp is mounted at /tmp (the runner removes what it makes; our own files are under $work).
  # The ip6table_filter module CI loads with sudo: this kernel offers it as a module; the sim needs the table, which docker's
  # own nftables backend provides when the module is absent. Nothing is loaded here.
  set +e
  docker run --rm --name "$name" --label "$label" ${GATE_INTEROP_CPUS:+--cpus "$GATE_INTEROP_CPUS"} -e "GATE_INTEROP_CPUS=${GATE_INTEROP_CPUS:-}" -v /var/run/docker.sock:/var/run/docker.sock \
    -v /tmp:/tmp -v "$wt:$wt:ro" -v "$lg:$lg:ro" -v "$out:$out" -e TMPDIR="$work" \
    -e "GATE_INTEROP_KEEP_LOGS=${GATE_INTEROP_KEEP_LOGS:-0}" -e "GATE_INTEROP_NOFILE=${GATE_INTEROP_NOFILE:-1048576}" -e "CELLS=$cells" -e "TESTS=$lane_tests" -e "IMAGE=$IMAGE" -e "WORK=$work" -e "REPO=$wt" -e "RESULTS=$out" \
    --workdir "$work" "$tag" bash "$lg/interop-cells.sh"
  rc=$?; set -e
  # Results the container wrote belong to root: hand them to us.
  docker run --rm -v "$out:$out" ubuntu:24.04 chown -R "$(id -u):$(id -g)" "$out" >/dev/null 2>&1 || true
  exit $rc
fi

# ---- parallel: N slots, each its own docker daemon -------------------------------------------------------------------------
cpus_total=$(nproc)
slot_cpus=${GATE_INTEROP_SLOT_CPUS:-$(( cpus_total / (par + 1) ))}
[ "$slot_cpus" -ge 2 ] || slot_cpus=2
serial_tests=${GATE_INTEROP_SERIAL_TESTS-goodput,longrtt,blackhole,handshakeloss,transferloss,handshakecorruption,transfercorruption,rebind-port,rebind-addr}
[ "$serial_tests" != - ] || serial_tests=""
mkdir -p "$pdir" "$out/job-logs"

# The jobs (interop-jobs.py): one file per job in $pdir/q-parallel and $pdir/q-serial, named in the order they start.
python3 -I "$lg/interop-jobs.py" "$wt/test-harness/quic-interop/peers.json" "$pdir" "$lane_tests" "$serial_tests" $cells
echo "== jobs: $(ls "$pdir/q-parallel" | wc -l) parallel on $par slots of $slot_cpus cpus, $(ls "$pdir/q-serial" | wc -l) serial after them (serial tests: ${serial_tests:-none})"

# A slot: a docker:28-dind container. Its socket and its /tmp are directories of ours, mounted at the same path in the daemon's
# container and in every runner container that uses it.
slot_start() { # <slot name> <cpuset or empty> <volume>
  local s=$1 cpuset=$2 vol=$3 d=$pdir/$1 i
  mkdir -p "$d/sock" "$d/tmp"; chmod 1777 "$d/tmp"
  if docker volume inspect "$vol" >/dev/null 2>&1; then
    if [ -n "$(docker ps -q --filter "volume=$vol")" ]; then echo "the cache $vol is in use by another container: is another parallel run on this host?"; return 1; fi
  else
    docker volume create --label ditchoom-gate=interop-dind-cache "$vol" >/dev/null && made_volumes+=("$vol")
  fi
  docker run -d --privileged --name "ditchoom-gate-dind-$runid-$s" --label "$label" -e DOCKER_TLS_CERTDIR= \
    ${cpuset:+--cpuset-cpus "$cpuset"} --ulimit "nofile=${GATE_INTEROP_NOFILE:-1048576}:${GATE_INTEROP_NOFILE:-1048576}" \
    -v "$vol:/var/lib/docker" -v "$d/sock:$d/sock" -v "$d/tmp:/tmp" "$dind_image" dockerd --host="unix://$d/sock/docker.sock" >/dev/null || return 1
  for i in $(seq 1 90); do
    docker exec -e "DOCKER_HOST=unix://$d/sock/docker.sock" "ditchoom-gate-dind-$runid-$s" docker info >/dev/null 2>&1 && break
    if [ "$i" = 90 ]; then echo "the daemon of slot $s did not come up"; docker logs --tail 30 "ditchoom-gate-dind-$runid-$s" 2>&1; return 1; fi
    sleep 1
  done
  docker save "$IMAGE" | docker exec -i -e "DOCKER_HOST=unix://$d/sock/docker.sock" "ditchoom-gate-dind-$runid-$s" docker load >/dev/null
}
slot_stop() { # <slot name>
  docker stop -t 30 "ditchoom-gate-dind-$runid-$1" >/dev/null 2>&1 || true
  docker rm -f "ditchoom-gate-dind-$runid-$1" >/dev/null 2>&1 || true
  docker run --rm -v "$pdir/$1:$pdir/$1" ubuntu:24.04 rm -rf "$pdir/$1/tmp" >/dev/null 2>&1 || true
}

# One job in a slot: the runner container, started on this host's daemon, with the slot's daemon as its docker.
job_run() { # <slot name> <job file>
  local s=$1 jobfile=$2 job cell extras jtests d=$pdir/$1 rc=0 jcpus=""
  read -r job cell extras jtests < "$jobfile"
  local jdir=$out/jobs/$job
  mkdir -p "$jdir" "$pdir/work-$job"
  [ -z "${GATE_INTEROP_CPUS:-}" ] || jcpus=$(python3 -I -c 'import sys;print(max(0.5, float(sys.argv[1]) / int(sys.argv[2])))' "$GATE_INTEROP_CPUS" "$par")
  docker run --rm --name "ditchoom-gate-runner-$runid-$job" --label "$label" -e "DOCKER_HOST=unix://$d/sock/docker.sock" \
    -v "$d/sock:$d/sock" -v "$d/tmp:/tmp" -v "$wt:$wt:ro" -v "$lg:$lg:ro" -v "$out:$out" -v "$pdir/work-$job:$pdir/work-$job" -e TMPDIR=/tmp \
    -e "GATE_INTEROP_CPUS=$jcpus" -e "GATE_INTEROP_KEEP_LOGS=${GATE_INTEROP_KEEP_LOGS:-0}" -e "GATE_INTEROP_NOFILE=${GATE_INTEROP_NOFILE:-1048576}" \
    -e "CELLS=$cell" -e "TESTS=$lane_tests" -e "JOB_TESTS=$jtests" -e "JOB_EXTRAS=$extras" -e "JOB_TAG=$job" \
    -e "IMAGE=$IMAGE" -e "WORK=$pdir/work-$job" -e "REPO=$wt" -e "RESULTS=$jdir" \
    --workdir "$pdir/work-$job" "$tag" bash "$lg/interop-cells.sh" > "$out/job-logs/$job.log" 2>&1 || rc=$?
  echo "$rc" > "$out/job-logs/$job.rc"
  echo "[$s] $job: runner exit $rc; $(grep -c 'exited with code' "$out/job-logs/$job.log") test runs"
  docker run --rm -v "$pdir/work-$job:$pdir/work-$job" ubuntu:24.04 rm -rf "$pdir/work-$job" >/dev/null 2>&1 || true
}

# A worker takes the jobs of a queue one by one (a job is claimed by the rename of its file, which only one worker wins).
worker() { # <slot name> <queue dir>
  local f
  while :; do
    f=$(ls "$2" 2>/dev/null | head -1) || true
    [ -n "$f" ] || break
    mv "$2/$f" "$pdir/claimed-$f" 2>/dev/null || continue
    job_run "$1" "$pdir/claimed-$f"
  done
}

phase() { # <queue name> <slots> <cpus per slot, 0 for all>
  local q=$pdir/q-$1 n=$2 c=$3 k s p pids=() slots=() cpuset
  [ -n "$(ls "$q" 2>/dev/null)" ] || return 0
  [ "$n" -le "$(ls "$q" | wc -l)" ] || n=$(ls "$q" | wc -l)
  for ((k = 0; k < n; k++)); do
    cpuset=""
    [ "$c" = 0 ] || cpuset="$(( k * c ))-$(( k * c + c - 1 ))"
    slots+=("$1$k")
    slot_start "$1$k" "$cpuset" "ditchoom-gate-dind-$k" || return 1
  done
  for s in "${slots[@]}"; do worker "$s" "$q" & pids+=($!); done
  for p in "${pids[@]}"; do wait "$p" || true; done
  for s in "${slots[@]}"; do slot_stop "$s"; done
}

set +e
phase parallel "$par" "$slot_cpus"
prc=$?
# The tests that depend on timing run alone, on every cpu, as in the serial run.
phase serial 1 0
src=$?
set -e

# The jobs' results become one set per cell (the judge reads them as it reads an unsharded run).
mkdir -p "$out/jobs"
dirs=$(ls -d "$out"/jobs/*/ 2>/dev/null || true)
if [ -n "$dirs" ]; then
  # shellcheck disable=SC2086
  python3 -I "$wt/.github/scripts/quic-interop-gate.py" merge "$out" $dirs || true
fi
for j in "$out"/jobs/*/; do
  if [ -s "$j/rig.txt" ] && [ ! -s "$out/rig.txt" ]; then cp "$j/rig.txt" "$out/rig.txt"; fi
  if [ -s "$j/rig-fault.txt" ]; then cp "$j/rig-fault.txt" "$out/rig-fault.txt"; fi
  for l in "$j"/logs__*; do if [ -d "$l" ]; then mv "$l" "$out/$(basename "$l")"; fi; done
done
# The merge keeps what two jobs both wrote once per job; the rig notes are not results.
rm -f "$out"/rig.shard-*.txt "$out"/rig-fault.shard-*.txt "$out"/rig.txt.shard-* 2>/dev/null || true
rm -rf "$out/jobs"
docker run --rm -v "$out:$out" ubuntu:24.04 chown -R "$(id -u):$(id -g)" "$out" >/dev/null 2>&1 || true
rc=0
[ "$prc" = 0 ] && [ "$src" = 0 ] || rc=1
for f in "$out"/job-logs/*.rc; do if [ "$(cat "$f")" != 0 ]; then rc=1; fi; done
exit $rc

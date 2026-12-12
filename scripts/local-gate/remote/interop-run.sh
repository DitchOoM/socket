#!/usr/bin/env bash
# Runs on the Linux docker host (sent over ssh by lane-interop.sh): builds the runner image and runs the requested cells inside
# the runner container. Our endpoint image ditchoom-gate-interop:local is already on this host (interop-build.sh built it here or
# lane-interop.sh streamed it from the build host). Needs docker and python3 only. Everything it writes is under
# ~/ditchoom-gate (the checkout, the image caches, the results); the images are tagged ditchoom-gate-*; the runner container is
# named after this run and removed at the end; no package or kernel module is installed or loaded on the host.
#
#   interop-run.sh <source archive> <out dir> <tests or -> <cell> [<cell> ...]     cell = our-client:<peer> | our-server:<peer>
set -euo pipefail
archive=$1 out=$2 tests=$3
shift 3
cells="$*"
base=$HOME/ditchoom-gate
wt=$base/interop-run-wt
work=/tmp/ditchoom-gate-interop-$$
min_free_gb=${GATE_INTEROP_MIN_FREE_GB:-10}
imgs_before=$(mktemp)
docker images -q --no-trunc | sort -u > "$imgs_before"
name=ditchoom-gate-runner-$$
cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  # Files the runner container wrote as root: removed from a container, since the host user cannot.
  [ -d "$work" ] && docker run --rm -v "$work:$work" ubuntu:24.04 rm -rf "$work" >/dev/null 2>&1 || true
  rm -rf "$work" 2>/dev/null || true
  # Containers and networks the runner's compose project (named after its directory, "runner") left behind.
  docker ps -aq --filter "label=com.docker.compose.project=runner" | xargs -r docker rm -f >/dev/null 2>&1 || true
  docker network ls -q --filter "label=com.docker.compose.project=runner" | xargs -r docker network rm >/dev/null 2>&1 || true
  # GATE_INTEROP_CLEAN_IMAGES=1: the images this run added (never one that was here before) are removed, for a shared host.
  if [ "${GATE_INTEROP_CLEAN_IMAGES:-0}" = 1 ]; then
    docker images -q --no-trunc | sort -u | comm -13 "$imgs_before" - | xargs -r docker rmi -f >/dev/null 2>&1 || true
    docker rmi -f ditchoom-gate-interop:local >/dev/null 2>&1 || true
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
# The runner makes its www, certs and download directories with tempfile(dir="/tmp") and hands the paths to docker, so the host's
# /tmp is mounted at /tmp (the runner removes what it makes; our own files are under $work).
# The ip6table_filter module CI loads with sudo: this kernel offers it as a module; the sim needs the table, which docker's
# own nftables backend provides when the module is absent. Nothing is loaded here.
set +e
docker run --rm --name "$name" ${GATE_INTEROP_CPUS:+--cpus "$GATE_INTEROP_CPUS"} -e "GATE_INTEROP_CPUS=${GATE_INTEROP_CPUS:-}" -v /var/run/docker.sock:/var/run/docker.sock \
  -v /tmp:/tmp -v "$wt:$wt:ro" -v "$base/in/lg-remote:$base/in/lg-remote:ro" -v "$out:$out" -e TMPDIR="$work" \
  -e "GATE_INTEROP_KEEP_LOGS=${GATE_INTEROP_KEEP_LOGS:-0}" -e "GATE_INTEROP_NOFILE=${GATE_INTEROP_NOFILE:-1048576}" -e "CELLS=$cells" -e "TESTS=$([ "$tests" = - ] && echo '' || echo "$tests")" -e "IMAGE=$IMAGE" -e "WORK=$work" -e "REPO=$wt" -e "RESULTS=$out" \
  --workdir "$work" "$tag" bash "$base/in/lg-remote/interop-cells.sh"
rc=$?; set -e
# Results the container wrote belong to root: hand them to us.
docker run --rm -v "$out:$out" ubuntu:24.04 chown -R "$(id -u):$(id -g)" "$out" >/dev/null 2>&1 || true
exit $rc

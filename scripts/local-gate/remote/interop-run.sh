#!/usr/bin/env bash
# Runs on the Linux docker host (sent over ssh by lane-interop.sh): builds our endpoint image from the commit's source
# archive, builds the runner image, and runs the requested cells inside the runner container. Everything it writes is under
# ~/ditchoom-gate (the checkout, the image caches, the results); the images are tagged ditchoom-gate-*; the runner container is
# named after this run and removed at the end; no package or kernel module is installed or loaded on the host.
#
#   interop-run.sh <source archive> <out dir> <tests or -> <cell> [<cell> ...]     cell = our-client:<peer> | our-server:<peer>
set -euo pipefail
archive=$1 out=$2 tests=$3
shift 3
cells="$*"
base=$HOME/ditchoom-gate
wt=$base/interop-wt
work=/tmp/ditchoom-gate-interop-$$
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}
name=ditchoom-gate-runner-$$
cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  # Files the runner container wrote as root: removed from a container, since the host user cannot.
  [ -d "$work" ] && docker run --rm -v "$work:$work" ubuntu:24.04 rm -rf "$work" >/dev/null 2>&1
  rm -rf "$work" 2>/dev/null || true
}
trap cleanup EXIT
mkdir -p "$wt" "$out" "$work"
tmp=$(mktemp -d "$base/interop-tmp.XXXXXX")
tar xzf "$archive" -C "$tmp"
rsync -a --delete --exclude='build/' --exclude='/.gradle/' --exclude='/.kotlin/' "$tmp/" "$wt/"
rm -rf "$tmp"
cd "$wt"

echo "== endpoint jar and image"
./gradlew :quic-quiche:quicInteropJar -PlinuxTargets=false --no-configuration-cache --max-workers="${GATE_MAX_WORKERS:-8}" --console=plain
IMAGE=ditchoom-gate-interop:local
docker build -q -t "$IMAGE" test-harness/quic-interop

echo "== runner image"
runner_sha=$(jq -r .runner test-harness/quic-interop/peer-images.json)
ctx=$base/interop-runner-ctx
rm -rf "$ctx"; mkdir -p "$ctx"
cp .github/scripts/patch-pyshark-reap.py "$ctx/"
cp .github/scripts/fetch-ppa-tshark.sh "$ctx/"
if [ -d "$base/tshark-last-good" ]; then LAST_GOOD="$base/tshark-last-good" .github/scripts/fetch-ppa-tshark.sh "$ctx/tshark-debs"
else .github/scripts/fetch-ppa-tshark.sh "$ctx/tshark-debs"; fi
rm -rf "$base/tshark-last-good"; cp -R "$ctx/tshark-debs" "$base/tshark-last-good"
cp "$base/in/lg-remote/interop-runner.Dockerfile" "$ctx/Dockerfile"
tag=ditchoom-gate-runner:$(cat "$ctx/tshark-debs/VERSION" | tr -c 'A-Za-z0-9.\n' '-')-${runner_sha:0:10}
docker image inspect "$tag" >/dev/null 2>&1 || docker build -q --build-arg "RUNNER_SHA=$runner_sha" -t "$tag" "$ctx"

echo "== cells: $cells"
# The runner makes its www, certs and download directories with tempfile(dir="/tmp") and hands the paths to docker, so the host's
# /tmp is mounted at /tmp (the runner removes what it makes; our own files are under $work).
# The ip6table_filter module CI loads with sudo: this kernel offers it as a module; the sim needs the table, which docker's
# own nftables backend provides when the module is absent. Nothing is loaded here.
set +e
docker run --rm --name "$name" -v /var/run/docker.sock:/var/run/docker.sock \
  -v /tmp:/tmp -v "$wt:$wt:ro" -v "$base/in/lg-remote:$base/in/lg-remote:ro" -v "$out:$out" -e TMPDIR="$work" \
  -e "CELLS=$cells" -e "TESTS=$([ "$tests" = - ] && echo '' || echo "$tests")" -e "IMAGE=$IMAGE" -e "WORK=$work" -e "REPO=$wt" -e "RESULTS=$out" \
  --workdir "$work" "$tag" bash "$base/in/lg-remote/interop-cells.sh"
rc=$?; set -e
# Results the container wrote belong to root: hand them to us.
docker run --rm -v "$out:$out" ubuntu:24.04 chown -R "$(id -u):$(id -g)" "$out" >/dev/null 2>&1 || true
exit $rc

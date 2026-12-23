#!/usr/bin/env bash
# Runs on the interop BUILD host (sent over ssh by lane-interop.sh): builds our endpoint image from the commit's source archive
# (the jar from :quic-quiche:quicInteropJar, docker build of test-harness/quic-interop) and tags it ditchoom-gate-interop:local; builds the runner image (the pinned quic-interop-runner and a tshark that follows a rebound path;
# needs jq, git, the Launchpad PPA reachable) and tags it ditchoom-gate-runner:current.
# Needs a JDK 21, gradle's prerequisites and docker. Everything it writes is under ~/ditchoom-gate.
#
#   interop-build.sh <source archive>   (lane-interop.sh has put interop-runner.Dockerfile in $GATE_LG_REMOTE, default ~/ditchoom-gate/in/lg-remote)
set -euo pipefail
archive=$1
base=$HOME/ditchoom-gate
wt=$base/interop-wt
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}
mkdir -p "$wt"
tmp=$(mktemp -d "$base/interop-tmp.XXXXXX")
tar xzf "$archive" -C "$tmp"
rsync -a --delete --exclude='build/' --exclude='/.gradle/' --exclude='/.kotlin/' "$tmp/" "$wt/"
rm -rf "$tmp"
cd "$wt"
echo "== endpoint jar and image"
./gradlew :quic-quiche:quicInteropJar -PlinuxTargets=false --no-configuration-cache --max-workers="${GATE_MAX_WORKERS:-8}" --console=plain ${GATE_GRADLE_EXTRA:-}
docker build -q -t ditchoom-gate-interop:local test-harness/quic-interop

echo "== runner image"
runner_sha=$(jq -r .runnerTree test-harness/quic-interop/peer-images.json)
ctx=$base/interop-runner-ctx
rm -rf "$ctx"; mkdir -p "$ctx"
cp .github/scripts/patch-pyshark-reap.py "$ctx/"
cp -R test-harness/quic-interop/runner "$ctx/runner"
cp test-harness/quic-interop/requirements.txt "$ctx/"
cp .github/scripts/fetch-ppa-tshark.sh "$ctx/"
if [ -d "$base/tshark-last-good" ]; then LAST_GOOD="$base/tshark-last-good" .github/scripts/fetch-ppa-tshark.sh "$ctx/tshark-debs"
else .github/scripts/fetch-ppa-tshark.sh "$ctx/tshark-debs"; fi
rm -rf "$base/tshark-last-good"; cp -R "$ctx/tshark-debs" "$base/tshark-last-good"
cp "${GATE_LG_REMOTE:-$base/in/lg-remote}/interop-runner.Dockerfile" "$ctx/Dockerfile"
tag=ditchoom-gate-runner:$(cat "$ctx/tshark-debs/VERSION" | tr -c 'A-Za-z0-9.\n' '-')-${runner_sha:0:10}-$(sha256sum "$ctx/requirements.txt" "$ctx/Dockerfile" | sha256sum | cut -c1-8)
docker image inspect "$tag" >/dev/null 2>&1 || docker build -q -t "$tag" "$ctx"

docker tag "$tag" ditchoom-gate-runner:current

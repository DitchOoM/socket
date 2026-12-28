#!/usr/bin/env bash
# Builds one test peer's image, up to three times: the base image comes from Docker Hub, which answers a runner with 502 or a timeout now
# and then. Only the download is tried again; no test runs here. As test-harness/compose-up-retry.sh does for the compose services.
#
# Usage: build-image.sh <tag> <folder> [docker build options]; DOCKER_BUILD_BACKOFF: seconds per attempt number (default 15).
set -uo pipefail
image="$1" folder="$2"
shift 2
for attempt in 1 2 3; do
  docker build -t "$image" "$@" "$folder" && exit 0
  [ "$attempt" = 3 ] && break
  wait=$((attempt * ${DOCKER_BUILD_BACKOFF:-15}))
  echo "::warning::the image $image was not built (attempt $attempt of 3), most likely a download from Docker Hub; again in ${wait}s"
  sleep "$wait"
done
echo "::error::the image $image was not built in 3 attempts"
exit 1

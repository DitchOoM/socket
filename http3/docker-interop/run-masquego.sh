#!/usr/bin/env bash
# Build + run masque-go (masquego/main.go) for MasqueGoTests: UDP tunnels (RFC 9298) against a stack that is not ours, as proxy and as client.
#
#   ./run-masquego.sh start    # build + run DETACHED, block until ready (CI)
#   ./run-masquego.sh stop     # stop + remove the container
#
# UDP 4438, on the host's own network: as a proxy it sends to an echo of the test's, and as a client it dials the test's proxy.
set -euo pipefail

IMAGE="http3-interop-masquego"
NAME="http3-interop-masquego"
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [[ "${1:-}" == "stop" ]]; then
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  echo "stopped $NAME"
  exit 0
fi

"$(dirname "${BASH_SOURCE[0]}")/build-image.sh" "$IMAGE" "$DIR/masquego"
docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --rm --name "$NAME" --network host -e MASQUE_ADDR=127.0.0.1:4438 "$IMAGE" >/dev/null
for _ in $(seq 1 30); do
  if docker logs "$NAME" 2>&1 | grep -q "masque-go on udp/"; then
    echo "masque-go ready on udp/4438"
    exit 0
  fi
  sleep 1
done
echo "ERROR: masque-go did not become ready within 30s" >&2
docker logs "$NAME" 2>&1 | tail -20 >&2 || true
docker rm -f "$NAME" >/dev/null 2>&1 || true
exit 1

#!/usr/bin/env bash
# Build + run the quic-go HTTP/3 server (quicgo/main.go) for QuicGoHttp3Tests: the public client against a second foreign stack.
#
#   ./run-quicgo.sh start      # build + run DETACHED, block until ready (CI)
#   ./run-quicgo.sh stop       # stop + remove the container
#
# TCP and UDP 4437 are the blackhole: HTTP/2 over TLS on TCP, and a UDP socket that reads and never answers (a network that swallows QUIC).
# UDP 4435 answers every path; UDP 4436 is where /goaway is asked (its GOAWAY is server-wide, so no other test shares it).
set -euo pipefail

IMAGE="http3-interop-quicgo"
NAME="http3-interop-quicgo"
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [[ "${1:-}" == "stop" ]]; then
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  echo "stopped $NAME"
  exit 0
fi

"$(dirname "${BASH_SOURCE[0]}")/build-image.sh" "$IMAGE" "$DIR/quicgo"
docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --rm --name "$NAME" -p 4435:4435/udp -p 4436:4436/udp -p 4437:4437/tcp -p 4437:4437/udp \
  -e HTTP3_ADDR=0.0.0.0:4435 -e HTTP3_GOAWAY_ADDR=0.0.0.0:4436 -e HTTP3_BLACKHOLE_ADDR=0.0.0.0:4437 "$IMAGE" >/dev/null
for _ in $(seq 1 30); do
  if [[ "$(docker logs "$NAME" 2>&1 | grep -c 'quic-go h3 server on udp/')" -ge 2 ]] && docker logs "$NAME" 2>&1 | grep -q "blackhole h2"; then
    echo "quic-go interop server ready on udp/4435 and udp/4436"
    exit 0
  fi
  sleep 1
done
echo "ERROR: quic-go interop server did not become ready within 30s" >&2
docker logs "$NAME" 2>&1 | tail -20 >&2 || true
docker rm -f "$NAME" >/dev/null 2>&1 || true
exit 1

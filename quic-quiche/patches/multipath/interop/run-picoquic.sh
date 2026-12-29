#!/usr/bin/env bash
# The same against picoquic (https://github.com/private-octopus/picoquic, MIT; built from its own source, nothing of it is in this repository),
# whose demo program is each end in turn. It offers paths 0 to 2 or none, and takes an offer of path 0 alone for none.
#
#   run-picoquic.sh <patched quiche tree> <picoquicdemo> [<bytes>]
#
# picoquicdemo binds to every address: run this where there is no other interface than loopback (`unshare -rn`, then `ip link set lo up`).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
quiche="$(cd "$1" && pwd)"
demo="$(realpath "$2")"
bytes="${3:-3000000}"
q="$quiche/target/release/examples/quiche-peer"
[ "$q" -nt "$here/quiche-peer.rs" ] || { echo "run.sh builds quiche-peer first" >&2; exit 2; }
out="$(mktemp -d)"
pid=""
trap '[ -z "$pid" ] || kill "$pid" 2>/dev/null; rm -rf "$out"' EXIT
bad=0
cd "$quiche/quiche"

judge() { # <name> <multipath expected of quiche> <picoquic's word for it, if it says one>
  sed "s/^/  /" "$out/quiche"
  local ok=1
  grep -q "^multipath=$2 " "$out/quiche" || ok=0
  if [ "$2" = true ]; then grep -qE "path_acks=[1-9]" "$out/quiche" || ok=0; else grep -q "path_acks=0 " "$out/quiche" || ok=0; fi
  if grep -q "^first=" "$out/quiche"; then
    awk '/^first=/ { gsub(/[^0-9 ]/, " "); if ($1 + $2 > 50000 && $3 + $4 > 50000) used = 1 } END { exit !used }' "$out/quiche" || ok=0
  fi
  if [ "$opt" = two ]; then grep -q "lost=true" "$out/quiche" || ok=0; fi
  [ -z "${3:-}" ] || grep -q "Enable multipath: $3" "$out/pico" || ok=0
  if [ "$ok" = 1 ]; then echo "ok   $1"; else echo "FAIL $1"; tail -20 "$out/pico"; bad=1; fi
}

quiche_client() { # <name> <expected> <quiche's option> <picoquic's options...>
  local name=$1 expected=$2 opt=$3
  shift 3
  "$demo" -p 4443 -c examples/cert.crt -k examples/cert.key -a hq-interop "$@" >"$out/pico" 2>&1 &
  pid=$!
  sleep 1
  timeout 60 "$q" client 4443 "$bytes" "$opt" hq >"$out/quiche" 2>&1 || echo "rc=$?" >>"$out/quiche"
  kill "$pid"
  wait "$pid" 2>/dev/null || true
  pid=""
  judge "$name" "$expected"
}

quiche_server() { # <name> <expected> <picoquic's word> <quiche's option> <picoquic's options...>
  local name=$1 expected=$2 word=$3 opt=$4 port=""
  shift 4
  : >"$out/quiche"
  timeout 60 "$q" server 0 "$bytes" "$opt" hq >"$out/quiche" 2>&1 &
  pid=$!
  until port="$(sed -n 's/^listening //p' "$out/quiche")" && [ -n "$port" ]; do kill -0 "$pid"; sleep 0.1; done
  timeout 60 "$demo" -n localhost -a hq-interop -o "$out" "$@" 127.0.0.1 "$port" "0:/$bytes" >"$out/pico" 2>&1 || echo "rc=$?" >>"$out/pico"
  wait "$pid" || true
  pid=""
  judge "$name" "$expected" "$word"
}

quiche_client "quiche client, picoquic server, paths at both" true paths -M
quiche_client "quiche client offers it, picoquic server does not" false paths
quiche_client "quiche client does not, picoquic server does" false plain -M
quiche_client "neither, quiche client" false plain
quiche_server "picoquic client, quiche server, paths at both" true Success paths -M
quiche_server "picoquic client offers it, quiche server does not" false Refused plain -M
quiche_server "picoquic client does not, quiche server does" false "" paths
quiche_client "quiche client opens a second path, both are used" true stay -M
# About one run in 18 fails here with "the transfer did not end" and no error at either end (9 of 160 counted). It is picoquic's: of what it
# had in flight on the path that ended, it does not send one packet again (1203 bytes of the stream are missing), and quiche waits for them. quiche
# acknowledged no packet that did not come. Any other end of this case is ours.
quiche_client "quiche client's first path dies in the middle" true two -M
quiche_server "picoquic client opens a second path, both are used" true Success stay -M -A 127.0.0.2/1
quiche_server "picoquic client's first path dies in the middle" true Success two -M -A 127.0.0.2/1
exit "$bad"

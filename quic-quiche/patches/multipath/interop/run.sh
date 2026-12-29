#!/usr/bin/env bash
# RFC 10069 against a foreign engine: quiche with our patches and noq (https://github.com/n0-computer/noq, Apache-2.0 or MIT; built from its own
# source, nothing of it is in this repository), each as client and as server, over the loopback interface.
#
#   run.sh <patched quiche tree> <noq tree> [<bytes>]
#
# Expected: with both offering it, multipath holds at both ends and quiche gets PATH_ACK and no ACK for its 1-RTT packets; with one of them
# not offering it, neither has it and no PATH_ACK comes. The transfer ends in every case.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
quiche="$(cd "$1" && pwd)"
noq="$(cd "$2" && pwd)"
bytes="${3:-3000000}"
cp "$here/quiche-peer.rs" "$quiche/quiche/examples/quiche-peer.rs"
cp "$here/noq-peer.rs" "$noq/noq/examples/noq-peer.rs"
(cd "$quiche/quiche" && cargo build --release --locked --example quiche-peer)
(cd "$noq" && cargo build --release --locked -p noq --example noq-peer)
q="$quiche/target/release/examples/quiche-peer"
n="$noq/target/release/examples/noq-peer"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
bad=0

pair() { # <name> <multipath expected> <server> <its option> <client> <its option>
  local name=$1 expected=$2 server=$3 sopt=$4 client=$5 copt=$6 pid port="" rc=0
  : >"$out/server"
  (cd "$quiche/quiche" && exec timeout 60 "$server" server 0 "$bytes" "$sopt") >"$out/server" 2>&1 &
  pid=$!
  until port="$(sed -n 's/^listening //p' "$out/server")" && [ -n "$port" ]; do
    kill -0 "$pid" 2>/dev/null || { cat "$out/server"; echo "FAIL $name: no server"; bad=1; return; }
    sleep 0.1
  done
  # shellcheck disable=SC2086 # an option of noq-peer can be two words
  (cd "$quiche/quiche" && timeout 60 "$client" client "$port" "$bytes" $copt) >"$out/client" 2>&1 || rc=$?
  wait "$pid" || rc=$?
  cat "$out/server" "$out/client" | sed "s/^/  /"
  local ok=1
  [ "$rc" = 0 ] || ok=0
  [ "$(cat "$out/server" "$out/client" | grep -c "^multipath=$expected read=$bytes")" = 2 ] || ok=0
  if [ "$sopt$copt" = paths4 ] || [ "$sopt$copt" = 4paths ]; then
    cat "$out/server" "$out/client" | grep -qE "path_ids=([4-9]|[1-9][0-9])" || ok=0
  fi
  if [ "$expected" = true ]; then
    cat "$out/server" "$out/client" | grep -qE "path_acks=[1-9]" || ok=0
  else
    cat "$out/server" "$out/client" | grep -q "path_acks=0 " || ok=0
  fi
  case "$sopt $copt" in
    *two* | *stay*) # quiche used both paths, and with `two` the first one's network went
      cat "$out/server" "$out/client" | awk '/^first=/ { gsub(/[^0-9 ]/, " "); if ($1 + $2 > 50000 && $3 + $4 > 50000) used = 1 } END { exit !used }' || ok=0
      case "$sopt $copt" in *two*) cat "$out/server" "$out/client" | grep -q "lost=true" || ok=0 ;; esac
      ;;
  esac
  if [ "$ok" = 1 ]; then echo "ok   $name"; else echo "FAIL $name (rc=$rc)"; bad=1; fi
}

pair "noq client, quiche server, both offer 0" true "$q" offer "$n" 1
pair "quiche client, noq server, both offer 0" true "$n" 1 "$q" offer
pair "noq client offers 4 paths, quiche server 0" true "$q" offer "$n" 4
pair "quiche client offers 0, noq server 4 paths" true "$n" 4 "$q" offer
pair "noq client, quiche server, 4 paths each, with ids" true "$q" paths "$n" 4
pair "quiche client, noq server, 4 paths each, with ids" true "$n" 4 "$q" paths
pair "noq client alone offers it" false "$q" plain "$n" 4
pair "quiche client alone offers it" false "$n" 0 "$q" offer
pair "noq server alone offers it" false "$n" 4 "$q" plain
pair "quiche server alone offers it" false "$q" offer "$n" 0
pair "noq client opens a second path, both are used" true "$q" stay "$n" "4 open"
pair "quiche client opens a second path, both are used" true "$n" 4 "$q" stay
pair "noq client's first path dies in the middle" true "$q" two "$n" "4 open"
pair "quiche client's first path dies in the middle" true "$n" 4 "$q" two
pair "noq client closes its first path in the middle" true "$q" stay "$n" "4 close"
pair "quiche at both ends, the first path dies in the middle" true "$q" stay "$q" two
exit "$bad"

#!/bin/bash
# One delayed block: Mac sender, readers on the Linux machine, the Linux machine's wired egress delayed by `netem-lab` (so ACKs come back late).
# RECV_SSH=<ssh alias> RECV_DIR=<folder with its sendq build> MAC_ADDR=<this Mac on the wire>
# mac-delay-run.sh <delay ms> <out> <rounds> <secs> <chunk> <every> <warm> <conns list, comma> <modes...>
# Takes the gate lock and the benchmark lock over there for the whole delay, always clears it (trap + deadman), checks it is clear.
B=$(cd "$(dirname "$0")"; pwd); delay=$1 out=$2 rounds=$3 secs=$4 chunk=$5 every=$6 warm=$7 conns=$8; shift 8
SSH="ssh -o RemoteCommand=none -o RequestTTY=no -o BatchMode=yes ${RECV_SSH:?}"
tag=sq$$
$SSH "rm -f /tmp/$tag.*"
$SSH "flock \$HOME/prepush/lock flock \$HOME/prepush/bench.lock bash -c '
  trap \"sudo -n netem-lab clear\" EXIT HUP INT TERM
  sudo -n netem-lab set $delay && touch /tmp/$tag.ready
  n=0; while [ ! -e /tmp/$tag.done ] && [ \$n -lt 1500 ]; do sleep 1; n=\$((n+1)); done'" &
holder=$!
cleanup() { $SSH "touch /tmp/$tag.done"; wait $holder; $SSH "tc qdisc show dev eth1 | head -1; rm -f /tmp/$tag.*"; }
trap cleanup EXIT
until $SSH "[ -e /tmp/$tag.ready ]"; do sleep 2; done   # waits here while a build holds the lock
echo "delay $delay ms set"
for c in ${conns//,/ }; do "$B/mac-run.sh" "$out" "$rounds" "$secs" wire "$c" "$chunk" "$every" 0 "$warm" "$@"; done

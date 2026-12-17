#!/bin/bash
# RECV_SSH=<ssh alias of the reading machine> RECV_DIR=<folder holding its sendq build> MAC_ADDR=<this Mac on the wire>
# mac.sh <out> <rounds> <secs> <readerhost: wire|loop> <conns> <chunk> <every> <lag> <warm> mode:n ...
B=$(cd "$(dirname "$0")"; pwd); out=$1 rounds=$2 secs=$3 where=$4 conns=$5 chunk=$6 every=$7 lag=$8 warm=$9; shift 9
port=47320; ad=${MAC_ADDR:?the address the readers dial}
for r in $(seq $rounds); do for m in "$@"; do
  port=$((port+1)); [ $port -gt 47900 ] && port=47321
  $B/sendq send $port $conns $secs ${m%%:*} ${m##*:} $lag > $B/s.json & s=$!
  $B/netmem.sh $s $B/n.json & g=$!
  sleep 0.3
  if [ $where = wire ]; then ssh -o RemoteCommand=none -o RequestTTY=no -o BatchMode=yes "$RECV_SSH" "timeout $((secs+30)) $RECV_DIR/sendq recv $ad $port $conns $chunk $every $warm" 2>$B/r.txt
  else $B/sendq recv ::1 $port $conns $chunk $every $warm 2>$B/r.txt; fi
  wait $s; wait $g
  echo "{\"round\":$r,\"where\":\"$where\",\"chunk\":$chunk,\"every\":$every,\"warm\":$warm,$(sed 's/^{//;s/}$//' $B/s.json),\"read_mb\":$(awk "{print \$2}" $B/r.txt),$(sed "s/^{//" $B/n.json)" >> $out
  sleep 1
done; done

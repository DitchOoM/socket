#!/bin/bash
# lin.sh <out> <rounds> <secs> <round trip ms> <rate> <conns> <chunk> <every> <lagus> <warm> mode:n ...   (run inside: unshare -Urnm)
# three namespaces: sender - router (bottleneck one way, delay on the way back) - receiver, so the delay is not in the sender's own queue.
D=$HOME/b1-sendq; out=$1 rounds=$2 secs=$3 delay=$4 rate=$5 conns=$6 chunk=$7 every=$8 lag=$9; shift 9; warm=$1; shift
cd $D
ip link set lo up
unshare -n sleep 100000 & S=$!; unshare -n sleep 100000 & R=$!; trap "kill $S $R" EXIT; sleep 0.3
ip link add ra type veth peer name sb; ip link add rc type veth peer name rd
ip link set sb netns $S; ip link set rd netns $R
ip addr add fd01::1/64 dev ra nodad; ip addr add fd02::1/64 dev rc nodad; ip link set ra up; ip link set rc up
sysctl -qw net.ipv6.conf.all.forwarding=1
ns() { local p=$1; shift; nsenter -t $p -n "$@"; }
ns $S sh -c "ip link set lo up; ip addr add fd01::2/64 dev sb nodad; ip link set sb up; ip -6 route add default via fd01::1"
ns $R sh -c "ip link set lo up; ip addr add fd02::2/64 dev rd nodad; ip link set rd up; ip -6 route add default via fd02::1"
tc qdisc add dev rc root tbf rate $rate burst 128kb limit ${QUEUE:-1250000} || exit 9   # the bottleneck, with a finite queue
tc qdisc add dev ra root netem limit 200000 delay ${delay}ms || exit 9
port=47400
for r in $(seq $rounds); do for m in "$@"; do
  port=$((port+1))
  ns $S taskset -c 8-11 ./sendq send $port $conns $secs ${m%%:*} ${m##*:} $lag > s.$$ & p=$!
  sleep 0.2
  ns $R taskset -c 4-7 timeout $((secs+30)) ./sendq recv fd01::2 $port $conns $chunk $every $warm 2>/dev/null
  wait $p
  echo "{\"round\":$r,\"delay\":$delay,\"rate\":\"$rate\",\"chunk\":$chunk,\"every\":$every,\"warm\":$warm,$(sed 's/^{//' s.$$)" >> $out
done; done; rm -f s.$$

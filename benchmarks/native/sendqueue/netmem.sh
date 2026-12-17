#!/bin/bash
# netmem.sh <pid to guard> <outfile>: samples network memory in use (KB: mbufs, 2/4/16 KB clusters) until the pid is gone; stops that pid past
# 200 MB (the pool holds 512 MB, so 39%).
pid=$1; out=$2; pk=0; sum=0; n=0
while kill -0 $pid 2>/dev/null; do
  kb=$(netstat -m | awk '/mbufs in use/{split($1,a,"/");k+=a[1]/2} /2KB clusters in use/{split($1,a,"/");k+=a[1]*2} /4KB clusters in use/{split($1,a,"/");k+=a[1]*4} /16KB clusters in use/{split($1,a,"/");k+=a[1]*16} END{printf "%d",k}')
  [ "${kb:-0}" -gt 204800 ] && { kill $pid; echo "GUARD: $kb KB, stopped" >&2; }
  [ "${kb:-0}" -gt $pk ] && pk=$kb; sum=$((sum+kb)); n=$((n+1)); last=${prev:-$kb}; prev=$kb; sleep 0.2
done
echo "{\"peak_net_kb\":$pk,\"mean_net_kb\":$((n?sum/n:0)),\"end_net_kb\":${last:-0},\"samples\":$n}" > $out

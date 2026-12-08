#!/usr/bin/env bash
# The stock server of the yardstick comparison (this library / Cronet / OkHttp, yardstick.sh): Caddy serving /1k and /10m
# over TLS (h1, h2, h3) and cleartext (h1, h2c) on four ports, with the committed bench.test certificate
# (src/androidTest/res/raw/bench_test_cert.pem and testcerts/bench.test.key; the benchmark APK trusts it through its
# network security config). Two Caddy processes share one root: tickets on (base, base+1 with a 1 s idle timeout for resumed
# connects, base+3 cleartext) and tickets off (base+2, for cold connects), as cronet-compare-caddy.py lays them out.
#
#   yardstick-server.sh local <workdir> <caddy> [base port=9443]   a server on this machine; the phone reaches it over Wi-Fi
#   yardstick-server.sh phone <workdir> <caddy-linux-arm64> [base port=9443]   the server on the phone itself (adb; both ends share its CPU)
#   yardstick-server.sh stop  <workdir>                            stops the processes this script started from <workdir>
#
# <caddy> is a stock Caddy 2.x binary for the target (the release tarballs on github.com/caddyserver/caddy; the phone takes
# linux_arm64). <workdir> is a scratch directory outside the repo. Nothing here names an address: the host a client uses
# is an argument of yardstick.sh. The phone mode needs ANDROID_SERIAL and touches only /data/local/tmp/yardstick.
set -euo pipefail
mode=${1:?usage: yardstick-server.sh local|phone|stop <workdir> [caddy] [base port]}
work=${2:?workdir}
caddy=${3:-}
base=${4:-9443}
here=$(cd "$(dirname "$0")" && pwd)
cert=$here/src/androidTest/res/raw/bench_test_cert.pem
key=$here/testcerts/bench.test.key
conf() { python3 "$here/cronet-compare-caddy.py" "$1" "$2" "$3"; }
on_ports="$base:0,$((base + 1)):1s,$((base + 3)):0:plain"
off_ports="$((base + 2)):0"

stage() { # <dir> <root as the server sees it>: www files, certificate, both configs
  local dir=$1 root=$2
  mkdir -p "$dir/www" "$dir/data"
  head -c 1024 /dev/zero | tr '\0' 'x' > "$dir/www/1k"
  [ -f "$dir/www/10m" ] || head -c 10485760 /dev/urandom > "$dir/www/10m"
  cp "$cert" "$dir/cert.pem"
  cp "$key" "$dir/key.pem"
  conf "$root" on "$on_ports" > "$dir/on.json"
  conf "$root" off "$off_ports" > "$dir/off.json"
}

case $mode in
  local)
    mkdir -p "$work"
    stage "$work" "$work"
    for t in on off; do
      HOME=$work XDG_DATA_HOME=$work/data XDG_CONFIG_HOME=$work/data nohup "$caddy" run --config "$work/$t.json" > "$work/$t.log" 2>&1 &
      echo $! >> "$work/pids"
    done
    sleep 2
    echo "server up from $work (pids: $(tr '\n' ' ' < "$work/pids"))"
    ;;
  phone)
    : "${ANDROID_SERIAL:?set ANDROID_SERIAL to the device}"
    remote=/data/local/tmp/yardstick
    mkdir -p "$work/stage"
    stage "$work/stage" "$remote"
    adb shell "mkdir -p $remote/www $remote/data"
    adb push "$caddy" $remote/caddy > /dev/null
    adb push "$work/stage/www/1k" "$work/stage/www/10m" $remote/www/ > /dev/null
    adb push "$work/stage/cert.pem" "$work/stage/key.pem" "$work/stage/on.json" "$work/stage/off.json" $remote/ > /dev/null
    adb shell "chmod 755 $remote/caddy"
    for t in on off; do
      adb shell "cd $remote && HOME=$remote XDG_DATA_HOME=$remote/data XDG_CONFIG_HOME=$remote/data nohup ./caddy run --config $remote/$t.json > $remote/$t.log 2>&1 < /dev/null &"
    done
    sleep 2
    adb shell "pidof caddy" | tr -d '\r' > "$work/phone-pids"
    echo "server up on the device (pids: $(cat "$work/phone-pids"))"
    ;;
  stop)
    if [ -f "$work/pids" ]; then
      while read -r pid; do kill "$pid" 2> /dev/null || true; done < "$work/pids"
      rm -f "$work/pids"
    fi
    if [ -f "$work/phone-pids" ]; then
      for pid in $(cat "$work/phone-pids"); do adb shell "kill $pid" || true; done
      rm -f "$work/phone-pids"
    fi
    ;;
  *) echo "mode must be local, phone or stop" >&2; exit 2 ;;
esac

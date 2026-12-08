#!/usr/bin/env bash
# The yardstick: this library against Cronet and OkHttp on one phone, to one stock server, on the same workloads, rounds
# interleaved. A small, reviewed set of arms, every one in the SAME APK (the R8-minified release androidTest APK of
# :benchmark-android, profileable, not debuggable) and compiled the same way (`cmd package compile -f -m speed`), each run in
# its own process (`am force-stop`, then one `am instrument`), so each stack's memory and CPU are its own.
#
#   ANDROID_SERIAL=<device> benchmarks/android-micro/yardstick.sh <outdir> <placement> <host> [rounds=2] [base port=9443]
#
#   placement phone  the server is Caddy on the phone (yardstick-server.sh phone, started here unless START_SERVER=0); <host> is
#                    127.0.0.1. Both ends share the phone's CPU, so every latency includes the server's run time, for every arm.
#   placement wifi   the server is Caddy on a machine off the phone (yardstick-server.sh local, started here unless START_SERVER=0),
#                    reached over Wi-Fi at <host>, an address given at run time and never written to a file of this repo.
#
# Arms (a round runs each once, in an order that rotates by one position per round, so no arm is always first):
#   ours            this library: the consumer `Http` client (HTTP/1.1), `H2Client` on a sans-io session (HTTP/2), `withHttp3Connection`;
#                   TCP on its owned selector loop (the only JVM TCP transport since alpha06)
#   ours-aa         the A/A control: the same arm again, in the same round. Its difference from `ours` is the noise floor.
#   cronet          Cronet 155 (cronet-bundled), HTTP cache off, one engine, direct executor, h1 / h2 (h3 has no row: see below)
#   okhttp          OkHttp 5.x, one client, cache off, connection kept, dispatcher per-host limit raised to 64, `Call.enqueue`
#   okhttp-blocking the same client through `Call.execute` on the caller's thread (lat and bulk only)
# OkHttp has no HTTP/3 and prints `none`. Cronet's QUIC refuses this server's private CA (ERR_QUIC_CERT_ROOT_NOT_KNOWN: its
# verifier takes only publicly known roots, and the one override, the debug.cronet.quic_local_anchors system property, needs a
# debuggable app AND a changed device property), so its h3 prints `none` too: h3 is this library's alone until the server
# has a publicly trusted certificate.
#
# Each window line carries p50/p99 and req/s (or MiB/s) beside the process's CPU per request (or per MiB: Process.getElapsedCpuTime,
# every thread, native ones included), voluntary and involuntary context switches per request, threads and active threads,
# PSS and, for c64, the Java heap and native PSS, GCs, and the battery temperature and thermal status at both ends of the window.
# Summarise with yardstick-summary.py <outdir>.
#
# Benchmarks of the Studio go through its guards: `~/llm/bin/bench-window studio ...` around this script (no model server runs
# during the window) and, for the wifi placement where the server runs on the Studio, ROUND_WRAP="<bench-guard command> --" so
# each round runs under bench-guard (it exits 75 when no clean round is possible: report that, do not retry around it).
# Refuses a Samsung device. Needs exactly one adb server and a phone nothing else is using.
#
# Environment: ROWS (replaces the default rows), ARMS (space separated subset), SKIP_BUILD=1, START_SERVER=0, WARMUP_S (3),
# MEASURE_S (10), CONNECTS (10), COOLDOWN_S (30 between runs), TEMP_CEIL_C (wait up to 5 min for the battery to cool to it),
# RUN_TIMEOUT (300), SERVER_DIR (scratch dir for the server's files), CADDY (the binary for the server; its target: arm64
# linux for the phone placement, this machine's for wifi), PLAN=1 (print the runs and the time they take, touch nothing).
set -euo pipefail

if [ "${1:-}" != __round ]; then
  out=${1:?usage: yardstick.sh <outdir> <phone|wifi> <host> [rounds] [base port]}
  placement=${2:?placement: phone or wifi}
  host=${3:?host the phone reaches the server at}
  rounds=${4:-2}
  base=${5:-9443}
fi
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
pkg=com.ditchoom.socket.benchmark.android.test
runner=$pkg/androidx.benchmark.junit4.AndroidBenchmarkRunner
warmup=${WARMUP_S:-3}
measure=${MEASURE_S:-10}
connects=${CONNECTS:-10}

# <arms> <protocol> <tls> <port offset> <phases> <connect kinds>. An arm followed by :a+b runs only those phases.
default_rows="ours,cronet,okhttp,okhttp-blocking:lat+bulk h1 false 3 lat,bulk,c64 -
ours,cronet,okhttp,okhttp-blocking:lat+bulk h1 true 0 lat,bulk,c64,connect cold,resumed
ours,cronet,okhttp h2 true 0 lat,bulk,c64,connect cold,resumed
ours,okhttp h2 false 3 lat,bulk,c64 -
ours h3 true 0 lat,bulk,c64,connect cold,resumed"
canonical="ours cronet okhttp ours-aa okhttp-blocking"
mapfile -t rows <<< "${ROWS:-$default_rows}"

# The arms of a row in this round's order: canonical order rotated by (round - 1), only those the row names, ours-aa beside ours.
plan_row() { # <round> <arms csv>
  local round=$1 spec=$2 names=" " a
  for a in ${spec//,/ }; do names+="${a%%:*} "; done
  case $names in *" ours "*) names+="ours-aa " ;; esac
  local -a ring=($canonical) picked=()
  local n=${#ring[@]} i
  for ((i = 0; i < n; i++)); do
    a=${ring[$(((i + round - 1) % n))]}
    case $names in *" $a "*) ;; *) continue ;; esac
    if [ -n "${ARMS:-}" ]; then case " $ARMS " in *" $a "*) ;; *) continue ;; esac; fi
    picked+=("$a")
  done
  echo "${picked[*]}"
}
arm_phases() { # <arm> <arms csv> <row phases>: the phases an arm runs in a row
  local arm=$1 spec=$2 phases=$3 a
  [ "$arm" = ours-aa ] && arm=ours
  for a in ${spec//,/ }; do
    if [ "${a%%:*}" = "$arm" ] && [ "$a" != "${a#*:}" ]; then echo "${a#*:}" | tr + ,; return; fi
  done
  echo "$phases"
}
estimate_s() { # <phases> <kinds> <arm>: seconds one run takes, startup and cooldown included
  local phases=$1 kinds=$2 arm=$3 t=$((6 + ${COOLDOWN_S:-30})) p
  for p in ${phases//,/ }; do
    case $p in
      lat | bulk | c64) t=$((t + warmup + measure + 1)) ;;
      connect)
        for k in ${kinds//,/ }; do
          if [ "$k" = resumed ] && [ "$arm" = cronet ]; then t=$((t + connects * 3 + 3)); else t=$((t + 5 + connects / 2)); fi
        done ;;
    esac
  done
  echo "$t"
}

if [ "${PLAN:-0}" = 1 ] && [ "${1:-}" != __round ]; then
  total=0
  for ((r = 1; r <= rounds; r++)); do
    rt=0
    for row in "${rows[@]}"; do
      read -r arms proto tls offset phases kinds <<< "$row"
      for arm in $(plan_row "$r" "$arms"); do
        ph=$(arm_phases "$arm" "$arms" "$phases"); s=$(estimate_s "$ph" "$kinds" "$arm"); rt=$((rt + s))
        echo "round $r  $arm $proto tls=$tls port+$offset phases=$ph  ~${s}s"
      done
    done
    echo "round $r: ~$((rt / 60)) min"; total=$((total + rt))
  done
  echo "total ~$((total / 60)) min for $rounds rounds (plus h3 'none' markers, one build/install)"
  exit 0
fi

: "${ANDROID_SERIAL:?set ANDROID_SERIAL to the device to measure}"
export ANDROID_SERIAL

thermal() { adb shell dumpsys thermalservice | tr -d '\r' | grep -m1 -i "thermal status" || true; }
battery_c() { adb shell dumpsys battery | tr -d '\r' | awk '/temperature/ {print $2 / 10; exit}'; }
settle() { # waits for the battery to cool to TEMP_CEIL_C (at most 5 min), then the fixed cooldown
  if [ -n "${TEMP_CEIL_C:-}" ]; then
    for _ in $(seq 1 30); do
      awk -v t="$(battery_c)" -v c="$TEMP_CEIL_C" 'BEGIN { exit !(t <= c) }' && break
      sleep 10
    done
  fi
  sleep "${COOLDOWN_S:-30}"
}

one() { # <outdir> <round> <arm> <proto> <tls> <offset> <phases> <kinds>
  local out=$1 round=$2 arm=$3 proto=$4 tls=$5 offset=$6 phases=$7 kinds=$8
  local stack=$arm
  [ "$arm" = ours-aa ] && stack=ours
  local tag="r${round}__${arm}__${proto}__tls-${tls}__p${offset}"
  echo "$(date +%T) $tag battery=$(battery_c)C $(thermal)" | tee -a "$out/progress.txt"
  adb shell am force-stop "$pkg" > /dev/null 2>&1 || true
  # A run that outlives its windows by minutes has hung: its watchdog has logged every thread's stack, so stop it.
  timeout "${RUN_TIMEOUT:-300}" adb shell am instrument -w -r -e class com.ditchoom.socket.benchmark.android.CronetCompare \
    -e host "$host" -e port $((base + offset)) -e resumePort $((base + 1)) -e coldPort $((base + 2)) \
    -e stack "$stack" -e proto "$proto" -e tls "$tls" -e phases "$phases" -e connectKinds "$kinds" \
    -e warmupS "$warmup" -e measureS "$measure" -e connects "$connects" -e androidx.benchmark.profiling.mode none \
    "$runner" < /dev/null > "$out/cc-$tag.txt" 2>&1 || {
    echo "TIMEOUT or failure" >> "$out/cc-$tag.txt"
    adb logcat -d -s CronetCompare > "$out/logcat-$tag.txt" 2>&1 || true
    adb shell am force-stop "$pkg" || true
  }
  grep -h "stream=CC\|Error in\|Exception" "$out/cc-$tag.txt" | sed 's/INSTRUMENTATION_STATUS: stream=//' | cut -c1-220 | head -12 || true
  settle
}

if [ "${1:-}" = __round ]; then
  round=$2
  for row in "${rows[@]}"; do
    read -r arms proto tls offset phases kinds <<< "$row"
    for arm in $(plan_row "$round" "$arms"); do
      one "$out" "$round" "$arm" "$proto" "$tls" "$offset" "$(arm_phases "$arm" "$arms" "$phases")" "$kinds"
    done
  done
  exit 0
fi

mkdir -p "$out"
maker=$(adb shell getprop ro.product.manufacturer | tr -d '\r' | tr 'A-Z' 'a-z')
[ "$maker" = samsung ] && { echo "refusing a Samsung device" >&2; exit 2; }
echo "device: $(adb shell getprop ro.product.model | tr -d '\r') sdk $(adb shell getprop ro.build.version.sdk | tr -d '\r')" | tee "$out/device.txt"
{ echo "git: $(git -C "$root" rev-parse --short HEAD) $(git -C "$root" status --porcelain | wc -l | tr -d ' ') dirty files"; echo "placement: $placement base port $base"; } >> "$out/device.txt"

if [ "${SKIP_BUILD:-0}" != 1 ]; then
  (cd "$root" && nice -n 15 ./gradlew --no-scan --max-workers=4 :benchmark-android:assembleReleaseAndroidTest -PappleTargets=false -PlinuxTargets=false) > "$out/build.log" 2>&1
  adb install -r -t "$root/benchmarks/android-micro/build/outputs/apk/androidTest/release/benchmark-android-release-androidTest.apk" > /dev/null
  adb shell cmd package compile -f -m speed "$pkg" > /dev/null
fi

server_dir=${SERVER_DIR:-$out/server}
if [ "${START_SERVER:-1}" = 1 ]; then
  : "${CADDY:?set CADDY to a stock Caddy 2.x binary for the machine that serves (linux arm64 for the phone placement)}"
  case $placement in
    phone) "$here/yardstick-server.sh" phone "$server_dir" "$CADDY" "$base" ;;
    wifi) "$here/yardstick-server.sh" local "$server_dir" "$CADDY" "$base" ;;
    *) echo "placement must be phone or wifi" >&2; exit 2 ;;
  esac
  trap '"$here/yardstick-server.sh" stop "$server_dir" || true' EXIT
fi

export out host base rounds warmup measure connects
for ((r = 1; r <= rounds; r++)); do
  # shellcheck disable=SC2086
  ${ROUND_WRAP:-} bash "$0" __round "$r" || { echo "round $r failed (exit $?)" | tee -a "$out/progress.txt"; exit 1; }
done
# The h3 rows of the stacks that cannot take part: one line each says so (nothing is measured).
for arm in cronet okhttp; do one "$out" 1 "$arm" h3 true 0 lat -; done
echo "$(date +%T) done battery=$(battery_c)C $(thermal)" | tee -a "$out/progress.txt"

#!/usr/bin/env bash
# ThreadSanitizer lane for the native code we own (qnet: poller, UDP, GRO scratch, batched-call probe).
#   scripts/tsan-native.sh [outdir]      outdir keeps the binary and both logs (default: a fresh temp dir)
# Passes only if (1) the deliberate race (--control) is reported by TSan inside qnet's own code, and (2) the real
# scenarios run with no report and exit 0. A lane that instrumented nothing fails (1). Needs clang or gcc with TSan.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
src="$here/socket-quic-quiche/src/jni/test/qnet_tsan.c"
out="${1:-$(mktemp -d)}"
mkdir -p "$out"
cc_bin="${CC:-$(command -v clang || command -v gcc)}"
"$cc_bin" -fsanitize=thread -O1 -g -fno-omit-frame-pointer -o "$out/qnet_tsan" "$src" -lpthread
export TSAN_OPTIONS="${TSAN_OPTIONS:-} suppressions=$here/socket-quic-quiche/src/jni/test/tsan.supp halt_on_error=0 exitcode=66"

# Linux 6.x maps memory above what the TSan runtime of gcc 13 / clang 18 accepts ("unexpected memory mapping"):
# run it with address-space randomisation off. Needs no privilege.
run=()
if command -v setarch >/dev/null 2>&1; then run=(setarch "$(uname -m)" -R); fi

set +e
"${run[@]}" "$out/qnet_tsan" --control >"$out/control.log" 2>&1
control=$?
"${run[@]}" "$out/qnet_tsan" >"$out/scenarios.log" 2>&1
scenarios=$?
set -e

if ! grep -q "WARNING: ThreadSanitizer: data race" "$out/control.log" || ! grep -q "qn_poller_wait" "$out/control.log"; then
  echo "tsan-native: the deliberate race was NOT reported (exit $control): the lane instruments nothing" >&2
  tail -20 "$out/control.log" >&2
  exit 1
fi
if [ "$scenarios" -ne 0 ] || grep -q "ThreadSanitizer" "$out/scenarios.log" || ! grep -q "scenarios finished" "$out/scenarios.log"; then
  echo "tsan-native: the scenarios reported (exit $scenarios); logs in $out" >&2
  head -60 "$out/scenarios.log" >&2
  exit 1
fi
echo "tsan-native: control reported, scenarios clean ($out)"

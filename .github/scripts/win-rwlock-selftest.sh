#!/usr/bin/env bash
# The race-free first use of a winpthreads rwlock (socket-quic-quiche/src/jni/qj_win_rwlock.c), proven on Windows.
#
#   win-rwlock-selftest.sh flags          the linker flags quiche_jni.dll is linked with to route every rwlock
#                                         call through qj_win_rwlock.c (build-linux.yaml uses these)
#   win-rwlock-selftest.sh build <dir>    cross-builds, with MinGW on Linux, <dir>/wrapped.exe (linked like the
#                                         DLL) and <dir>/control.exe (winpthreads as shipped)
#   win-rwlock-selftest.sh run <dir>      on Windows: wrapped.exe must pass and control.exe must fail, the
#                                         control showing that the test still forces the race it guards against
set -euo pipefail

wrap_flags() {
  local fn flags=""
  for fn in rdlock wrlock tryrdlock trywrlock timedrdlock timedwrlock; do
    flags="$flags${flags:+,}--wrap=pthread_rwlock_$fn"
  done
  echo "-Wl,$flags"
}

case "${1:-}" in
  flags)
    wrap_flags
    ;;
  build)
    out="${2:?usage: $0 build <dir>}"
    mkdir -p "$out"
    src="$(cd "$(dirname "$0")/../.." && pwd)/socket-quic-quiche/src/jni/test/win_rwlock_selftest.c"
    cc=x86_64-w64-mingw32-gcc
    # -static: winpthreads linked in, as -Bstatic -lpthread links it into quiche_jni.dll.
    "$cc" -O2 -Wall -Werror -static -DQJ_RWLOCK_WRAPPED -o "$out/wrapped.exe" "$src" \
      "$(wrap_flags)" -Wl,--wrap=pthread_mutex_init -lpthread
    "$cc" -O2 -Wall -Werror -static -o "$out/control.exe" "$src" -Wl,--wrap=pthread_mutex_init -lpthread
    echo "built $out/wrapped.exe and $out/control.exe"
    ;;
  run)
    dir="${2:?usage: $0 run <dir>}"
    rc=0
    echo "=== wrapped (as quiche_jni.dll is linked): must pass"
    "$dir/wrapped.exe" || { echo "::error::the wrapped rwlock failed its first use under a forced race"; rc=1; }
    echo "=== control (winpthreads as shipped): must fail"
    if "$dir/control.exe"; then
      echo "::error::the control passed: the test no longer forces the race, so the wrapped pass proves nothing"
      rc=1
    fi
    exit "$rc"
    ;;
  *)
    echo "usage: $0 flags | build <dir> | run <dir>" >&2
    exit 2
    ;;
esac

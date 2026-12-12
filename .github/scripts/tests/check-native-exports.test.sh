#!/usr/bin/env bash
#
# The native export check passes a listing that carries every name the Kotlin sources bind, and fails, naming the
# entry point, when one is gone: a JNI external (the Windows DLL without JniNetShim.nSpecLayout), an FFM downcall,
# and a Mach-O listing's underscore-prefixed names count as exported. The names come from the real Kotlin sources.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../check-native-exports.py"
pass=0
fail=0

check() { # <name> <expected-exit> <actual-exit> <output> <needle>
  local name="$1" want="$2" got="$3" out="$4" needle="$5"
  if [ "$want" != "$got" ] || ! grep -qF -- "$needle" <<<"$out"; then
    echo "FAIL: $name — expected exit $want and '$needle', got exit $got"; echo "$out" | sed 's/^/    /'
    fail=$((fail + 1)); return
  fi
  echo "ok: $name"; pass=$((pass + 1))
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
: > "$tmp/lib.dll"

# Writes a listing of every name in <sets> except <drop>, one per line, each prefixed by <prefix>.
listing() { # <out> <sets> <drop> <prefix>
  python3 -I - "$script" "$@" <<'PY'
import importlib.util, sys
script, out, sets, drop, prefix = sys.argv[1:6]
spec = importlib.util.spec_from_file_location("exports", script)
m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
names = [n for s in sets.split(",") for n in m.SETS[s]() if n != drop]
open(out, "w").write("".join(f"\t[ 1] {prefix}{n}\n" for n in names))
PY
}

listing "$tmp/full.txt" jni-quiche,ffm-quiche "" ""
out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-quiche,ffm-quiche --exports "$tmp/full.txt" 2>&1)"; rc=$?
check "a listing with every carried name passes" 0 "$rc" "$out" "ok: lib.dll exports every entry point"

out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-quiche,jni-qnet --exports "$tmp/full.txt" 2>&1)"; rc=$?
check "a library that claims qnet but lacks it fails on nSpecLayout" 1 "$rc" "$out" \
  "jni-qnet: Java_com_ditchoom_quic_quiche_JniNetShim_nSpecLayout"

listing "$tmp/no-recv.txt" jni-quiche,ffm-quiche quiche_conn_recv ""
out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-quiche,ffm-quiche --exports "$tmp/no-recv.txt" 2>&1)"; rc=$?
check "a missing FFM downcall is named" 1 "$rc" "$out" "ffm-quiche: quiche_conn_recv"

listing "$tmp/macho.txt" jni-qnet,ffm-qnet "" "_"
out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-qnet,ffm-qnet --exports "$tmp/macho.txt" 2>&1)"; rc=$?
check "Mach-O's leading underscore is the same export" 0 "$rc" "$out" "ok: "

# libditchoom_qnet carries qnet alone: a listing of exactly its names passes, and one that lacks a downcall names it.
listing "$tmp/qnet.txt" jni-qnet,ffm-qnet "" ""
out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-qnet,ffm-qnet --exports "$tmp/qnet.txt" 2>&1)"; rc=$?
check "libditchoom_qnet's names alone satisfy the qnet sets" 0 "$rc" "$out" "ok: "
listing "$tmp/qnet-short.txt" jni-qnet,ffm-qnet qn_udp_send ""
out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-qnet,ffm-qnet --exports "$tmp/qnet-short.txt" 2>&1)"; rc=$?
check "a libditchoom_qnet without qn_udp_send is refused" 1 "$rc" "$out" "ffm-qnet: qn_udp_send"
out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-quiche --exports "$tmp/qnet.txt" 2>&1)"; rc=$?
check "qnet's library carries no quiche entry point" 1 "$rc" "$out" "jni-quiche: Java_com_ditchoom_quic_quiche_JniQuicheApi_"

out="$(python3 -I "$script" --library "$tmp/lib.dll" --carries jni-quic --exports "$tmp/full.txt" 2>&1)"; rc=$?
check "an unknown set is refused" 1 "$rc" "$out" "unknown set(s) ['jni-quic']"

echo "check-native-exports: $pass passed, $fail failed"
[ "$fail" = 0 ]

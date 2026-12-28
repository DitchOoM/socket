#!/usr/bin/env bash
# scripts/native-slices.py: the three slices of the :quic-quiche test binary together are the whole binary, each test in exactly one slice, a
# measurement test in none, a class added later in slice 3; and two slices that overlap, or a pattern before the first `slice`, fail.
set -u
here="$(cd "$(dirname "$0")" && pwd)"; repo="$here/../../.."
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
fail() { echo "FAIL: $*"; exit 1; }
tree() { mkdir -p "$1/scripts" "$1/quic-quiche"; cp "$repo/scripts/native-slices.py" "$1/scripts/"; cp "$repo/quic-quiche/test-slices.txt" "$repo/quic-quiche/measure-test-classes.txt" "$1/quic-quiche/"; }
tree "$work/a"
# One test for every pattern of slices 1 and 2, a class no pattern names, a measurement class.
{ grep -v '^#' "$work/a/quic-quiche/test-slices.txt" | grep -v '^slice' | sed 's/\*$/Sample.aTest/'
  echo "com.ditchoom.quic.quiche.core.edge.ABrandNewTests.aTest"
  echo "com.ditchoom.quic.quiche.core.edge.DecodeRateMeasureTests.aMeasurement"; } >"$work/names.txt"
out="$(python3 -I "$work/a/scripts/native-slices.py" check "$work/names.txt" 2>&1)" || fail "the slices as committed: $out"
echo "$out" | grep -q "slice 3: 1\$" || fail "the new class is not alone in slice 3: $out"
f3="$(python3 -I "$work/a/scripts/native-slices.py" filter 3)"
case "$f3" in "*-"*DecodeRateMeasureTests.*) ;; *) fail "slice 3 does not leave the measurement tests out: $f3" ;; esac
tree "$work/b"; sed -i.bak 's/^com.ditchoom.quic.quiche.core.edge.D\*$/com.ditchoom.quic.quiche.core.edge.Co*/' "$work/b/quic-quiche/test-slices.txt"
python3 -I "$work/b/scripts/native-slices.py" check "$work/names.txt" >/dev/null 2>&1 && fail "overlapping slices pass"
tree "$work/c"; { echo "com.ditchoom.quic.quiche.X*"; cat "$work/c/quic-quiche/test-slices.txt"; } >"$work/c/quic-quiche/t" && mv "$work/c/quic-quiche/t" "$work/c/quic-quiche/test-slices.txt"
python3 -I "$work/c/scripts/native-slices.py" filter 1 >/dev/null 2>&1 && fail "a pattern before the first slice passes"
echo "ok: the three slices are the whole binary"
echo "passed=1 failed=0"

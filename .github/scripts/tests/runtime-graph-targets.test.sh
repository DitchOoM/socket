#!/usr/bin/env bash
#
# .github/scripts/runtime-graph-targets.py: a dependency whose Linux lines were left out of a runtime-graph.txt written on a Mac.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
pass=0 fail=0 out=""
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$out"; fail=$((fail + 1)); fi; }
grep -qE '^ +run: python3 -I \.github/scripts/runtime-graph-targets\.py \.$' "$root/.github/workflows/preflight.yaml"
check "preflight runs it" $?
fx="$(mktemp -d)"; trap 'rm -rf "$fx"' EXIT
git -C "$fx" init -q; mkdir "$fx/m"
judge() { printf '%s\n' "$@" >"$fx/m/runtime-graph.txt"; git -C "$fx" add m/runtime-graph.txt; out="$(python3 -I "$root/.github/scripts/runtime-graph-targets.py" "$fx" 2>&1)"; rc=$?; }
out="$(python3 -I "$root/.github/scripts/runtime-graph-targets.py" "$root" 2>&1)"; check "this repository: no line is missing" $?
judge 'linuxArm64ApiElements io' 'linuxX64ApiElements io' 'macosArm64ApiElements io' 'macosArm64ApiElements kit'
check "a dependency of the Mac's alone: red, with both lines" "$([ $rc -eq 1 ] && grep -qF '`linuxX64ApiElements kit`' <<<"$out" && grep -qF '`linuxArm64ApiElements kit`' <<<"$out" && echo 0 || echo 1)"
judge 'linuxArm64ApiElements io' 'linuxArm64ApiElements loop' 'linuxX64ApiElements io' 'linuxX64ApiElements loop' 'macosArm64ApiElements io'
check "Linux has more of its own: green" "$rc"
judge 'macosArm64ApiElements io'
check "a module without Linux targets: green" "$rc"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]

#!/usr/bin/env bash
#
# scripts/SharedStateCheck.java: its selftest, the real tree is clean, a new class with an atomic and no line fails by name, a model that does
# not name its class fails, and a class whose state is gone fails until its line is.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/SharedStateCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "${tmp:?}"' EXIT
mkdir -p "$tmp/scripts" "$tmp/a/src/commonMain" "$tmp/a/src/jvmTest"
expect() { # <what> <text that has to be told, or `clean`>
  out="$(java "$check" "$tmp" 2>&1)"; local got=$?
  if [ "$2" = clean ]; then [ "$got" = 0 ] && return; else [ "$got" = 1 ] && grep -qF "$2" <<<"$out" && return; fi
  echo "FAIL: $1 (exit $got)"; echo "$out"; fail=1
}

printf 'package a\nclass Turn { private val taken = AtomicInt(0) }\n' > "$tmp/a/src/commonMain/Turn.kt"
printf '# owed: 0\n' > "$tmp/scripts/shared-state.txt"
expect "a class without a line" "a/Turn.kt:Turn: holds state that several threads see"

printf 'package a\nimport org.jetbrains.lincheck.datastructures.Operation\nclass TurnLincheckTest { val other = 1 }\n' > "$tmp/a/src/jvmTest/TurnLincheckTest.kt"
printf '# owed: 0\na/Turn.kt:Turn modelled TurnLincheckTest.kt\n' > "$tmp/scripts/shared-state.txt"
expect "a model that does not name its class" "TurnLincheckTest.kt does not name Turn"

printf 'package a\nimport org.jetbrains.lincheck.datastructures.Operation\nclass TurnLincheckTest { val turn = Turn() }\n' > "$tmp/a/src/jvmTest/TurnLincheckTest.kt"
expect "a class with its model" clean

printf '# owed: 0\na/Turn.kt:Turn owed\n' > "$tmp/scripts/shared-state.txt"
expect "one more owed than the file says" "1 are owed"

printf 'package a\nclass Turn { private var taken = 0 }\n' > "$tmp/a/src/commonMain/Turn.kt"
expect "a class whose state is gone" "holds no shared state any more"

[ "$fail" = 0 ] && echo "shared-state: ok"
exit "$fail"

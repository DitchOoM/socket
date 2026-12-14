#!/usr/bin/env bash
#
# The repository names no real device, and the check really finds one: proved against a throwaway
# repository and a hash list of made-up identifiers, so no real one appears here.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
script="$here/../assert-no-device-id.py"
root="$(cd "$here/../../.." && pwd)"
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

hash() { printf %s "dev:$(printf %s "$1" | tr a-z A-Z)" | python3 -c 'import hashlib,sys; print(hashlib.sha256(sys.stdin.buffer.read()).hexdigest())'; }

out="$(python3 "$script" --root "$root" 2>&1)"; rc=$?
check "tracked files name no real device" 0 "$rc" "$out" "ok:"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
git -C "$tmp" init -q
{ hash "ZZ00TEST0001"; hash "00000000-0000TEST0000FAKE"; } > "$tmp/hashes"

run() { # <file-content> -> OUT/RC
  printf '%s\n' "$1" > "$tmp/f.txt"
  git -C "$tmp" add f.txt
  OUT="$(python3 "$script" --root "$tmp" --hashes "$tmp/hashes" 2>&1)"; RC=$?
}

run 'SERIAL="${SERIAL:-ZZ00TEST0001}"'
check "an Android serial as a default fails" 1 "$RC" "$OUT" "f.txt:1: a real device identifier"
run 'DEVICE=00000000-0000test0000fake ./walk.sh'
check "a UDID fails whatever its case" 1 "$RC" "$OUT" "a real device identifier"
run 'id=XZZ00TEST0001 other=ZZ00TEST00012 and ZZ00TEST000'
check "longer or shorter neighbours pass" 0 "$RC" "$OUT" "ok:"
grep -q "ZZ00TEST0001" <<<"$OUT" && { echo "FAIL: the check printed an identifier"; fail=$((fail + 1)); }

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]

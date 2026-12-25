#!/usr/bin/env bash
# quiche's own Rust tests, with the tests our patches add, on the patched tree (the production library's patches):
#
#   quiche-rust-tests.sh <work dir>     clones the pinned quiche there, applies the series, runs `cargo test --lib`, judges
#   quiche-rust-tests.sh --judge <cargo's output> <list of the red ones> <patches dir>     judges an output only
#
# The tests that are red are exactly those of quic-quiche/patches/upstream-tests-red, each with its patch and its reason: another red one
# fails the run, and so does one of the list that is green, or that no longer exists. Nothing is run twice.
set -euo pipefail

judge() { # <output> <list> <patches dir>
  local out=$1 list=$2 patches=$3 work bad=0 test patch rest
  work="$(mktemp -d)"
  sed -nE 's/^test (.*[^ ]) \.\.\. FAILED$/\1/p' "$out" | LC_ALL=C sort -u >"$work/red"
  sed -nE 's/^test (.*[^ ]) \.\.\. ok$/\1/p' "$out" | LC_ALL=C sort -u >"$work/green"
  sed '/^#/d' "$list" | cut -f1 | LC_ALL=C sort >"$work/listed"
  if ! grep -qE '^test result: ' "$out"; then echo "FAIL: the suite did not come to its end (no 'test result' line)"; bad=1; fi
  if ! [ -s "$work/green" ]; then echo "FAIL: no test passed: the output does not name them"; bad=1; fi
  while IFS=$'\t' read -r test patch rest; do
    case "$test" in '' | '#'*) continue ;; esac
    if [ "$(awk -F'\t' '{ print NF }' <<<"$rest")" != 2 ]; then echo "FAIL: $test: a line has four columns: test, patch, what it expects, why not"; bad=1; fi
    grep -qE "^$patch( |\$)" "$patches/series" || { echo "FAIL: $test: no patch of the series is called $patch"; bad=1; }
  done <"$list"
  while read -r test; do echo "FAIL: $test is listed twice"; bad=1; done < <(uniq -d "$work/listed")
  while read -r test; do echo "FAIL: $test is red, and not in the list"; bad=1; done < <(LC_ALL=C comm -23 "$work/red" "$work/listed")
  while read -r test; do
    if grep -qxF -- "$test" "$work/green"; then echo "FAIL: $test is green: take its line out of the list"; else echo "FAIL: $test is in the list and did not run"; fi
    bad=1
  done < <(LC_ALL=C comm -13 "$work/red" <(uniq "$work/listed"))
  echo "quiche's own tests: $(wc -l <"$work/green" | tr -d ' ') green, $(wc -l <"$work/red" | tr -d ' ') red, $(wc -l <"$work/listed" | tr -d ' ') of them known"
  rm -rf "$work"
  return "$bad"
}

if [ "${1:-}" = --judge ]; then
  judge "$2" "$3" "$4"
  exit
fi

repo="$(cd "$(dirname "$0")/../.." && pwd)"
patches="$repo/quic-quiche/patches"
work="${1:?usage: quiche-rust-tests.sh <work dir>}"
version="$(sed -nE 's/^quiche[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$repo/gradle/libs.versions.toml" | head -1)"
tree="$work/quiche-$version"
mkdir -p "$work"
[ ! -e "$tree" ] || { echo "$tree is there already: give an empty folder" >&2; exit 2; }
# As the build clones it. No submodule: BoringSSL comes with the `boring` crate.
for attempt in 1 2 3; do
  git clone --quiet --depth 1 --branch "$version" https://github.com/cloudflare/quiche.git "$tree" && break
  rm -rf "$tree"
  [ "$attempt" -lt 3 ] || { echo "quiche $version did not clone" >&2; exit 1; }
  sleep $((attempt * 10))
done
"$patches/tools/apply.sh" "$tree" production >"$work/apply.log" || { cat "$work/apply.log"; exit 1; }
cp "$repo/quic-quiche/cargo/Cargo.lock" "$tree/Cargo.lock"
cp "$repo/rust-toolchain.toml" "$tree/rust-toolchain.toml"
rc=0
(cd "$tree/quiche" && cargo test --locked --lib) >"$work/tests.log" 2>&1 || rc=$?
if ! grep -qE '^test result: ' "$work/tests.log"; then tail -60 "$work/tests.log"; fi
if judge "$work/tests.log" "$patches/upstream-tests-red" "$patches"; then exit 0; fi
sed -n '/^failures:$/,$p' "$work/tests.log" | head -400
echo "cargo ended with $rc"
exit 1

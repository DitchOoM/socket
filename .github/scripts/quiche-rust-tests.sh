#!/usr/bin/env bash
# quiche's own Rust tests, with the tests our patches add, on the patched tree (the production library's patches):
#
#   quiche-rust-tests.sh <work dir>     clones the pinned quiche there, applies the series, runs `cargo test --lib`, judges
#   quiche-rust-tests.sh --judge <cargo's output> <list of the red ones> <patches dir>     judges an output only
#
# The tests that are red are exactly those of quic-quiche/patches/upstream-tests-red, each with its patch and its reason: another red one
# fails the run, and so does one of the list that is green, or that no longer exists. Nothing is run twice.
#
# The number of tests, cases counted one by one, is that of quic-quiche/patches/upstream-tests-total, exactly: a case of a parametrised test, or a test
# of quiche itself, that a patch lost is in no list. Whoever changes a test of the series changes the number.
#
# The names read from the output are as many as cargo itself counted, or the run fails: a line that another one broke in two names no test.
# The tests our patches add are those of quic-quiche/patches/upstream-tests-ours, and every one of them has to have run: a test that a
# refit of a patch lost is not missed by its absence alone.
set -euo pipefail

added_tests() { # <patches dir>: the test functions that the production library's patches add, each with its patch
  local file libs
  while read -r file libs; do
    case "$file" in '' | '#'*) continue ;; esac
    case ",${libs:-production}," in *,production,*) ;; *) continue ;; esac
    awk -v file="$file" '/^[+ ][ \t]*#\[(test|rstest)\]/ { attribute = 1 }
      /^[+ ][ \t]*(pub )?fn / { name = $0; sub(/^.*fn /, "", name); sub(/[^A-Za-z0-9_].*/, "", name)
        if (attribute && /^\+/) print name, file; attribute = 0 }
      /^@@/ { attribute = 0 }' "$1/$file"
  done <"$1/series"
}

judge() { # <output> <list> <patches dir>
  local out=$1 list=$2 patches=$3 work bad=0 test patch rest
  work="$(mktemp -d)"
  sed -nE 's/^test (.*[^ ]) \.\.\. FAILED$/\1/p' "$out" | LC_ALL=C sort -u >"$work/red"
  sed -nE 's/^test (.*[^ ]) \.\.\. ok$/\1/p' "$out" | LC_ALL=C sort -u >"$work/green"
  sed '/^#/d' "$list" | cut -f1 | LC_ALL=C sort >"$work/listed"
  if ! grep -qE '^test result: ' "$out"; then echo "FAIL: the suite did not come to its end (no 'test result' line)"; bad=1; fi
  if ! [ -s "$work/green" ]; then echo "FAIL: no test passed: the output does not name them"; bad=1; fi
  # "test result: FAILED. 1206 passed; 11 failed; ...", one line for the one binary of --lib.
  local green red counted
  green=$(wc -l <"$work/green" | tr -d ' ') red=$(wc -l <"$work/red" | tr -d ' ')
  counted="$(sed -nE 's/^test result: .* ([0-9]+) passed; ([0-9]+) failed;.*/\1 \2/p' "$out")"
  if [ "$counted" != "$green $red" ]; then
    echo "FAIL: cargo counted '$counted' (passed failed), its output names '$green $red': a line of it is broken"
    bad=1
  fi
  local total
  total="$(sed '/^#/d' "$patches/upstream-tests-total")"
  if [ "$((green + red))" != "$total" ]; then
    echo "FAIL: $((green + red)) tests ran, and upstream-tests-total says '$total': find the ones that are gone, or write the new number"
    bad=1
  fi
  # A case of a parametrised test is called <test>::<case>.
  sed '/^#/d' "$patches/upstream-tests-ours" | cut -f1 | LC_ALL=C sort >"$work/ours"
  while read -r test; do echo "FAIL: $test is listed twice in upstream-tests-ours"; bad=1; done < <(uniq -d "$work/ours")
  while read -r test; do echo "FAIL: $test is a test of our patches, and did not run"; bad=1; done < <(
    cat "$work/green" "$work/red" | awk 'NR == FNR { ran[$0]; n = split($0, part, "::"); at = part[1]
      for (i = 2; i <= n; i++) { ran[at]; at = at "::" part[i] }; next } !($0 in ran)' - "$work/ours")
  while read -r test patch; do echo "FAIL: $patch adds the test $test, which is not in upstream-tests-ours"; bad=1; done < <(
    added_tests "$patches" | awk 'NR == FNR { sub(/.*::/, ""); have[$0]; next } !($1 in have)' "$work/ours" -)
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
  echo "quiche's own tests: $green green, $red red, $(wc -l <"$work/listed" | tr -d ' ') of them known; $(wc -l <"$work/ours" | tr -d ' ') are of our patches"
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
# Two files: a line of the one written into a line of the other names no test.
# With qlog, as the diagnosis library has it: the tests of 0084-qlog-off-the-loop.patch are compiled only then.
(cd "$tree/quiche" && cargo test --locked --lib --features qlog) >"$work/tests.log" 2>"$work/errors.log" || rc=$?
if ! grep -qE '^test result: ' "$work/tests.log"; then tail -60 "$work/errors.log"; tail -20 "$work/tests.log"; fi
if judge "$work/tests.log" "$patches/upstream-tests-red" "$patches"; then exit 0; fi
sed -n '/^failures:$/,$p' "$work/tests.log" | head -400
echo "cargo ended with $rc"
exit 1

#!/usr/bin/env bash
# scripts/reorg/migrate-alpha21.py: each rewrite, switched on by its name, turns the `before` tree of its fixture into the
# `after` tree and changes nothing the second time; what a rewrite must leave alone is in the same files; what the script
# only reports is in `report.txt` (path:line: text, relative to the tree).
# Fixture: fixtures/migrate-alpha21/<case>/{before,after}/, `args` (flags, one line, optional), `report.txt` (optional).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fails=0
ok() { echo "ok: $1"; }
bad() { echo "FAIL: $1"; fails=$((fails + 1)); }

for case in "$here"/fixtures/migrate-alpha21/*/; do
    name=$(basename "$case")
    work="$tmp/$name"
    cp -R "$case/before" "$work"
    args=""
    [[ -f "$case/args" ]] && args=$(<"$case/args")
    # shellcheck disable=SC2086
    out=$(python3 "$root/scripts/reorg/migrate-alpha21.py" $args "$work" 2>&1) || true
    if diff -r "$case/after" "$work" > "$tmp/diff.txt"; then ok "$name: the tree is as expected"; else bad "$name: the tree differs"; cat "$tmp/diff.txt"; fi
    # shellcheck disable=SC2086
    out2=$(python3 "$root/scripts/reorg/migrate-alpha21.py" $args "$work" 2>&1) || true
    if diff -r "$case/after" "$work" > /dev/null && ! grep -q 'lines in [1-9][0-9]* files' <<<"$out2"; then ok "$name: a second run changes nothing"; else bad "$name: a second run changed the tree"; echo "$out2"; fi
    got=$(grep -F ': by hand: ' <<<"$out" | sed "s#^$work/##" | sort -u || true)
    want=""
    [[ -f "$case/report.txt" ]] && want=$(sort -u "$case/report.txt")
    if [[ "$got" == "$want" ]]; then ok "$name: the places for a person"; else bad "$name: the report differs"; diff <(echo "$want") <(echo "$got") || true; fi
done

# the switches
if python3 "$root/scripts/reorg/migrate-alpha21.py" --list | grep -q '^A1.on'; then ok "A1 is on by default"; else bad "A1 is not on by default"; fi
if [[ $(python3 "$root/scripts/reorg/migrate-alpha21.py" --list | grep -c $'\ton\t') == 1 ]]; then ok "A1 is the only rewrite on by default"; else bad "more than A1 is on by default"; fi
cp -R "$here/fixtures/migrate-alpha21/a1/before" "$tmp/off"
python3 "$root/scripts/reorg/migrate-alpha21.py" --disable A1 "$tmp/off" > /dev/null || true
if diff -r "$here/fixtures/migrate-alpha21/a1/before" "$tmp/off" > /dev/null; then ok "--disable A1 leaves the tree"; else bad "--disable A1 changed the tree"; fi
cp -R "$here/fixtures/migrate-alpha21/a1/before" "$tmp/dry"
python3 "$root/scripts/reorg/migrate-alpha21.py" --dry-run "$tmp/dry" > /dev/null || true
if diff -r "$here/fixtures/migrate-alpha21/a1/before" "$tmp/dry" > /dev/null; then ok "--dry-run leaves the tree"; else bad "--dry-run changed the tree"; fi
# a dry run says what it would change, as a diff
out=$(python3 "$root/scripts/reorg/migrate-alpha21.py" --dry-run "$tmp/dry" 2>&1) || true
if grep -q '^--- a/' <<<"$out" && grep -q '^+++ b/' <<<"$out" && grep -q '^@@ ' <<<"$out"; then ok "--dry-run prints the diff"; else bad "--dry-run prints no diff"; echo "$out"; fi
cp -R "$here/fixtures/migrate-alpha21/a1/before" "$tmp/skip"
python3 "$root/scripts/reorg/migrate-alpha21.py" --skip docs "$tmp/skip" > /dev/null || true
if diff -r "$here/fixtures/migrate-alpha21/a1/before/docs" "$tmp/skip/docs" > /dev/null; then ok "--skip leaves a folder"; else bad "--skip changed the folder"; fi

[[ $fails -eq 0 ]] || { echo "$fails failed"; exit 1; }
echo "all passed"

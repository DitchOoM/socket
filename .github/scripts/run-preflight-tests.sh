#!/usr/bin/env bash
# Runs the script tests of a preflight list (`<seconds> <file>` per line, `#` lines and blank lines skipped) and names each that failed.
# Usage: run-preflight-tests.sh <list> <tests dir>
set -u
list="$1" dir="$2"
failed=()
while read -r secs name; do
  case "$secs" in '' | '#'*) continue ;; esac
  echo "== $name"
  bash "$dir/$name" || { failed+=("$name"); echo "::error title=Preflight script test::$name failed"; }
done < "$list"
[ ${#failed[@]} -eq 0 ] || { printf 'failed: %s\n' "${failed[@]}"; exit 1; }

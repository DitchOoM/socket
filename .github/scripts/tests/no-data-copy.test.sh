#!/usr/bin/env bash
#
# scripts/NoDataCopyCheck.java: its selftest, the real tree is clean, a planted public `copy` in a copy of the dumps fails naming the
# class, a stale allow-list line fails, and (when the commit is in this clone) the dumps from before the data classes became @Value
# classes fail.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/NoDataCopyCheck.java"
fail=0

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
out="$(java "$check" "$root" 2>&1)" || { echo "FAIL: the real tree"; echo "$out"; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/scripts"
(cd "$root" && git ls-files -- '*/api/macos/*.klib.api' 'api/macos/*.klib.api' ':!docs' | tar -cf - -T -) | tar -xf - -C "$tmp"
cp "$root/scripts/data-copy-allowed.txt" "$tmp/scripts/"

dump="$(ls "$tmp"/quic/api/macos/*.klib.api | head -1)"
printf '\nfinal class com.ditchoom.quic/PlantedPair : kotlin/Any { // x\n    final fun copy(kotlin/Int = ..., kotlin/Int = ...): com.ditchoom.quic/PlantedPair // x\n}\n' >> "$dump"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "com.ditchoom.quic/PlantedPair has a public copy" <<<"$out"; then
  echo "FAIL: a planted public copy was not caught (exit $got)"; echo "$out"; fail=1
fi

cp "$root/scripts/data-copy-allowed.txt" "$tmp/scripts/"
echo "com.ditchoom.quic/RetiredName a pair that is gone" >> "$tmp/scripts/data-copy-allowed.txt"
rm -f "$tmp"/quic/api/macos/*.klib.api; (cd "$root" && git show "HEAD:quic/api/macos/quic.klib.api") > "$dump"
out="$(java "$check" "$tmp" 2>&1)"; got=$?
if [ "$got" != 1 ] || ! grep -qF "RetiredName has no public copy any more" <<<"$out"; then
  echo "FAIL: a stale allow-list line was not caught (exit $got)"; echo "$out"; fail=1
fi

old=eba570a0a7
if git -C "$root" cat-file -e "$old^{commit}" 2>/dev/null; then
  rm -rf "$tmp/old"; mkdir -p "$tmp/old/scripts"
  (cd "$root" && git ls-tree -r --name-only "$old" | grep -E '(^|/)api/macos/[^/]*\.klib\.api$' | grep -v '^docs/' | xargs git archive "$old") | tar -x -C "$tmp/old"
  cp "$root/scripts/data-copy-allowed.txt" "$tmp/old/scripts/"
  out="$(java "$check" "$tmp/old" 2>&1)"; got=$?
  if [ "$got" != 1 ] || ! grep -qF "com.ditchoom.quic/CloseAsked has a public copy" <<<"$out"; then
    echo "FAIL: the dumps from before the change were not caught (exit $got)"; echo "$out" | tail -3; fail=1
  fi
fi

[ "$fail" = 0 ] && echo "no-data-copy: ok"
exit "$fail"

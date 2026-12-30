#!/usr/bin/env bash
#
# scripts/ClassInitCheck.java: its selftest compiles small sources with one circle of initialisers each (a parent that holds a child, an
# interface that holds an implementation, two objects that read each other, ...) and the same without: each circle is named, no other is.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"

out="$(java "$root/scripts/ClassInitCheck.java" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
grep -q "selftest ok" <<<"$out" || { echo "FAIL: selftest did not say ok"; echo "$out"; exit 1; }
echo "PASS class-init"

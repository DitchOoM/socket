#!/usr/bin/env bash
#
# scripts/BaselineProfileClassesCheck.java: its selftest builds modules with a profile and an AAR; a rule whose class is not in the AAR is red
# and named, every class present is green, a profile without an AAR is red, a tree without any profile is red. Then a module read end
# to end through --root: red naming the class its AAR lacks, green once the AAR holds every class the profile names.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/BaselineProfileClassesCheck.java"

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
grep -q "selftest ok" <<<"$out" || { echo "FAIL: selftest did not say ok"; echo "$out"; exit 1; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/tcp/src/androidMain/baselineProfiles" "$work/tcp/build/outputs/aar" "$work/jar"
printf '# generated\nHSPLcom/x/Conn;->read()V\nHSPLcom/x/Gone;->read()V\n' > "$work/tcp/src/androidMain/baselineProfiles/baseline-prof.txt"
mkdir -p "$work/jar/com/x" && echo x > "$work/jar/com/x/Conn.class"
(cd "$work/jar" && jar cfM ../classes.jar .)
(cd "$work" && jar cfM tcp/build/outputs/aar/tcp-release.aar classes.jar)
if java "$check" --root "$work" >/dev/null 2>&1; then echo "FAIL: green with a rule for a class the AAR lacks"; exit 1; fi
red="$(java "$check" --root "$work" 2>&1)"
grep -q "com/x/Gone is not in tcp-release.aar" <<<"$red" || { echo "FAIL: the missing class was not named"; echo "$red"; exit 1; }
printf '# generated\nHSPLcom/x/Conn;->read()V\n' > "$work/tcp/src/androidMain/baselineProfiles/baseline-prof.txt"
java "$check" --root "$work" >/dev/null 2>&1 || { echo "FAIL: red with every class present"; java "$check" --root "$work"; exit 1; }
echo "PASS baseline-profile-classes"

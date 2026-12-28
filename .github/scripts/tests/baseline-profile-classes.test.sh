#!/usr/bin/env bash
#
# scripts/BaselineProfileClassesCheck.java (every module that has to carry a baseline profile carries one that names its own classes) and
# scripts/BaselineProfileApply.java (puts a generated profile into an AAR and the module metadata that names it): their selftests, and
# an end-to-end run on a repository made here. A repository with no AAR is red, so a path that changed cannot pass by looking at nothing.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/BaselineProfileClassesCheck.java"
apply="$root/scripts/BaselineProfileApply.java"

for t in "$check" "$apply"; do
  out="$(java "$t" --selftest 2>&1)" || { echo "FAIL: selftest of $(basename "$t")"; echo "$out"; exit 1; }
  grep -q "selftest ok" <<<"$out" || { echo "FAIL: $(basename "$t") selftest did not say ok"; echo "$out"; exit 1; }
done

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
printf ':\ttransport-android\n:io\tio-android\n' > "$work/modules.txt"
if java "$check" --repo "$work/repo" --modules "$work/modules.txt" >/dev/null 2>&1; then echo "FAIL: green on a repository with no AAR"; exit 1; fi

# One AAR per module: a classes.jar with one class, no profile yet.
mk() { # <artifactId> <class path without .class>
  local d="$work/repo/com/ditchoom/$1/1.0" s="$work/src-$1"
  mkdir -p "$d" "$s/c"
  echo x > "$s/c/$(basename "$2").class"
  mkdir -p "$s/c/$(dirname "$2")" && mv "$s/c/$(basename "$2").class" "$s/c/$2.class"
  (cd "$s/c" && jar cfM "$s/classes.jar" .)
  echo '<manifest/>' > "$s/AndroidManifest.xml"
  (cd "$s" && jar cfM "$d/$1-1.0.aar" classes.jar AndroidManifest.xml)
  printf '{"files": [{"name": "%s-1.0.aar", "url": "%s-1.0.aar", "size": 1, "sha512": "00", "sha256": "00", "sha1": "00", "md5": "00"}]}\n' "$1" "$1" > "$d/$1-1.0.module"
}
mk transport-android com/ditchoom/a/A
mk io-android com/ditchoom/b/B

red="$(java "$check" --repo "$work/repo" --modules "$work/modules.txt" 2>&1)" && { echo "FAIL: green with AARs that carry no profile"; exit 1; }
grep -q "transport-android" <<<"$red" && grep -q "io-android" <<<"$red" || { echo "FAIL: the modules without a profile were not named"; echo "$red"; exit 1; }

mkdir -p "$work/bundle/transport-android" "$work/bundle/io-android"
printf 'HSPLcom/ditchoom/a/A;-><init>()V\n' > "$work/bundle/transport-android/baseline-prof.txt"
printf 'HSPLcom/ditchoom/zzz/Gone;-><init>()V\n' > "$work/bundle/io-android/baseline-prof.txt"
java "$apply" --repo "$work/repo" --bundle "$work/bundle" --modules "$work/modules.txt" --delta "$work/delta" >"$work/apply.log" 2>&1 || { echo "FAIL: apply refused a good bundle"; cat "$work/apply.log"; exit 1; }
[ -f "$work/delta/com/ditchoom/io-android/1.0/io-android-1.0.aar" ] && [ -f "$work/delta/com/ditchoom/io-android/1.0/io-android-1.0.module" ] || { echo "FAIL: the delta lacks the changed files"; exit 1; }
red="$(java "$check" --repo "$work/repo" --modules "$work/modules.txt" 2>&1)" && { echo "FAIL: green with a rule whose class is not in the AAR"; exit 1; }
grep -q "io-android" <<<"$red" && ! grep -q "transport-android" <<<"$red" || { echo "FAIL: not exactly the module with the stale rule was named"; echo "$red"; exit 1; }
if java "$apply" --repo "$work/repo" --bundle "$work/bundle" --modules "$work/modules.txt" >/dev/null 2>&1; then echo "FAIL: apply wrote a second profile into an AAR that has one"; exit 1; fi
printf 'HSPLcom/ditchoom/b/B;-><init>()V\n' > "$work/bundle/io-android/baseline-prof.txt"
rm -rf "$work/repo"; mk transport-android com/ditchoom/a/A; mk io-android com/ditchoom/b/B
java "$apply" --repo "$work/repo" --bundle "$work/bundle" --modules "$work/modules.txt" >/dev/null 2>&1 || { echo "FAIL: apply refused the fixed bundle"; exit 1; }
java "$check" --repo "$work/repo" --modules "$work/modules.txt" >/dev/null 2>&1 || { echo "FAIL: red with every module carrying its profile"; java "$check" --repo "$work/repo" --modules "$work/modules.txt"; exit 1; }
echo "PASS baseline-profile-classes"

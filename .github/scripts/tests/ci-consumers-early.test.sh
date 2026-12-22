#!/usr/bin/env bash
# The .ci consumer projects must compile against the SOURCE tree early (composite build, -PsourceTree), in a job of its own that
# waits for nothing, and consumer-smoke's settings must map every artifact the consumer names to its project.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="$here/../../workflows/build-linux.yaml"
settings="$here/../../../.ci/consumer-smoke/settings.gradle.kts"
build="$here/../../../.ci/consumer-smoke/build.gradle.kts"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
body="$(awk '/^  consumers-early:/{f=1;next} f&&/^  [a-z]/{exit} f' "$wf")"
check "a consumers-early job exists" "$([ -n "$body" ] && echo 0 || echo 1)"
check "it waits for no other job" "$(printf '%s\n' "$body" | grep -q '^    needs:' && echo 1 || echo 0)"
check "it compiles main and test against the source tree" "$(printf '%s' "$body" | grep -q -- '-PsourceTree=../..' && printf '%s' "$body" | grep -q compileKotlinJvm && printf '%s' "$body" | grep -q compileTestKotlinJvm && echo 0 || echo 1)"
# every com.ditchoom:<name>:$socketVersion the consumer declares has a substitution
missing=""
for a in $(grep -o 'com.ditchoom:[a-z0-9-]*:\$socketVersion' "$build" | grep -v natives | sed 's/com.ditchoom://; s/:.*//' | sort -u); do
  grep -q "module(\"com.ditchoom:$a\")" "$settings" || missing="$missing $a"
done
check "every artifact the consumer declares is substituted by its project (missing:${missing:- none})" "$([ -z "$missing" ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]

#!/usr/bin/env bash
# scripts/ownership-checks.sh against a stub ./gradlew: a check that did not run is never a pass, and checkers whose tests fail are not kept.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "${tmp:?}"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$out" | tail -5; fail=$((fail + 1)); fi; }
repo="$tmp/repo"
mkdir -p "$repo/scripts" "$repo/gradle" "$repo/build-logic/ownership/src" "$repo/a/src/commonMain"
cp "$root/scripts/ownership-checks.sh" "$root/scripts/OwnershipNamesCheck.java" "$repo/scripts/"
printf 'kotlin = "1"\n' > "$repo/gradle/libs.versions.toml"
touch "$repo/build-logic/ownership/build.gradle.kts" "$repo/build-logic/ownership/settings.gradle.kts"
printf 'package com.ditchoom.a\nclass Link { fun close() {} }\n' > "$repo/a/src/commonMain/Link.kt"
printf 'owned com/ditchoom/a/Link close\n' > "$repo/build-logic/ownership/ownership.txt"
# STUB_TESTS=red: the checkers' own tests fail. STUB_NOTES: how many compile tasks leave a note. STUB_BUILD=red: the compile fails.
cat > "$repo/gradlew" <<'STUB'
#!/usr/bin/env bash
if [ "$1" = -p ]; then
  [ "${STUB_TESTS:-}" != red ] || exit 1
  mkdir -p "$2/build/libs"; echo jar > "$2/build/libs/ownership.jar"; echo built >> "$STUB_OUT/builds"; exit 0
fi
printf '%s\n' "$@" > "$STUB_OUT/args"
for a in "$@"; do case "$a" in -Pownership.notes=*) notes="${a#*=}" ;; esac; done
i=0; while [ "$i" -lt "${STUB_NOTES:-2}" ]; do echo checked > "$notes/_m${i}_compileKotlinJvm"; i=$((i + 1)); done
if [ "${STUB_BUILD:-}" = red ]; then echo "e: file:///a.kt:1:1 [NOT_GIVEN_BACK] 'link' is lost."; exit 1; fi
STUB
chmod +x "$repo/gradlew"
export STUB_OUT="$tmp/out" OWNERSHIP_HOME="$tmp/home"
mkdir "$STUB_OUT"
run() { out="$("$repo/scripts/ownership-checks.sh" "$@" 2>&1)"; rc=$?; }

export STUB_TESTS=red
run compileKotlinJvm
check "checkers whose tests fail stop the run and are not kept" "$([ $rc -ne 0 ] && [ ! -e "$STUB_OUT/args" ] && [ -z "$(ls "$tmp/home" 2>/dev/null)" ] && echo 0 || echo 1)"
unset STUB_TESTS
run compileKotlinJvm --init-script /some/file
check "a run whose compilations all left their note passes" "$([ $rc -eq 0 ] && grep -q '2 compilations, no report' <<<"$out" && echo 0 || echo 1)"
check "it takes nothing from a cache" "$(grep -qx -- --no-build-cache "$STUB_OUT/args" && echo 0 || echo 1)"
run compileKotlinJvm
check "the checkers are built once" "$([ $rc -eq 0 ] && [ "$(wc -l < "$STUB_OUT/builds" | tr -d ' ')" = 1 ] && echo 0 || echo 1)"
STUB_NOTES=0 run compileKotlinJvm
check "a build that compiled nothing with the checkers fails" "$([ $rc -ne 0 ] && echo 0 || echo 1)"
run compileKotlinJvm compileKotlinJs
check "a target without a note fails, though another has one" "$([ $rc -ne 0 ] && grep -q 'compileKotlinJs compiled nothing' <<<"$out" && echo 0 || echo 1)"
STUB_BUILD=red run compileKotlinJvm
check "a report fails and is shown" "$([ $rc -ne 0 ] && grep -q NOT_GIVEN_BACK <<<"$out" && echo 0 || echo 1)"
printf 'owned com/ditchoom/a/Link closed\n' > "$repo/build-logic/ownership/ownership.txt"
run compileKotlinJvm
check "a name that nothing declares fails" "$([ $rc -ne 0 ] && grep -q 'has no function closed' <<<"$out" && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]

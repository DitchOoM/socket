#!/usr/bin/env bash
# scripts/kotlin-next.sh against a fake Maven (file://) and a stub ./gradlew: the ordering of Kotlin versions (alpha < beta < RC < stable),
# nothing newer, a red step that does not stop the others, the same version at the same commit done once, and no answer = exit 2.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "${tmp:?}"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$out" | tail -12; fail=$((fail + 1)); fi; }
script="$root/scripts/kotlin-next.sh"

# --- the ordering
order() { printf '%s\n' "${@:2}" | "$script" --newest "$1"; }
check "Alpha < Beta < RC < stable: the newest of all four is the stable" "$([ "$(order 2.5.0 2.5.20-Alpha1 2.5.20-Beta1 2.5.20-RC 2.5.20)" = 2.5.20 ] && echo 0 || echo 1)"
check "a stable 2.5.20 is above its own RC2, Beta2 and Alpha3, whatever the order they come in" "$([ "$(order 2.5.0 2.5.20 2.5.20-RC2 2.5.20-Beta2 2.5.20-Alpha3)" = 2.5.20 ] && echo 0 || echo 1)"
check "RC2 is above RC, Beta9 is below RC" "$([ "$(order 2.5.0 2.5.20-RC 2.5.20-RC2 2.5.20-Beta9)" = 2.5.20-RC2 ] && echo 0 || echo 1)"
check "Beta1 is above Alpha9; Beta10 is above Beta2 (numbers, not text)" "$([ "$(order 2.5.0 2.5.20-Alpha9 2.5.20-Beta1)" = 2.5.20-Beta1 ] && [ "$(order 2.5.0 2.5.20-Beta2 2.5.20-Beta10)" = 2.5.20-Beta10 ]  && echo 0 || echo 1)"
check "2.5.0 is above 2.5.0-RC2 and below 2.5.20-Alpha1" "$([ "$(order 2.5.0-RC2 2.5.0)" = 2.5.0 ] && [ "$(order 2.5.0 2.5.0-RC2 2.5.20-Alpha1)" = 2.5.20-Alpha1 ] && echo 0 || echo 1)"
check "dev, eap and titan builds are no candidates" "$([ -z "$(order 2.5.0 2.5.20-dev-5 2.5.20-eap-9 2.6.0-titan-1 2.5.20-M1)" ] && echo 0 || echo 1)"
check "nothing above the current one: nothing is printed" "$([ -z "$(order 2.5.20-Beta1 2.5.0 2.5.20-Alpha2 2.5.20-Beta1)" ] && echo 0 || echo 1)"
check "--stable --same-major picks the newest stable of our major only" "$([ "$(printf '9.5.1\n9.6.0-rc01\n9.6.0\n10.0.0\n' | "$script" --newest 9.5.1 --stable --same-major)" = 9.6.0 ] && echo 0 || echo 1)"

# --- the whole run, on a stub repository
meta() { # meta <dir> <versions...>
  local dir="$1"
  shift
  mkdir -p "$dir"
  { echo '<metadata><versioning><versions>'; for v in "$@"; do echo "<version>$v</version>"; done; echo '</versions></versioning></metadata>'; } > "$dir/maven-metadata.xml"
}
fake="$tmp/maven"
meta "$fake/org/jetbrains/kotlin/kotlin-gradle-plugin" 2.4.0 2.5.0-RC 2.5.0 2.5.20-Alpha1 2.5.20-Beta1 2.5.20-dev-1
meta "$fake/com/google/devtools/ksp/symbol-processing-gradle-plugin" 2.3.13 2.3.16 2.5.0-1.0.1
meta "$fake/dev/drewhamilton/poko/poko-gradle-plugin" 0.23.1 0.23.2
meta "$fake/org/jetbrains/kotlinx/kotlinx-coroutines-core" 1.11.0 1.12.0-RC 1.12.0 2.0.0
meta "$fake/org/jlleitschuh/gradle/ktlint-gradle" 14.2.0 15.0.1
meta "$fake/com/android/tools/build/gradle" 9.5.1 9.6.0-rc01
repo="$tmp/repo"
mkdir -p "$repo/scripts" "$repo/gradle"
cp "$script" "$root/scripts/kotlin_next_versions.py" "$root/scripts/kotlin-next-no-poko.init.gradle" "$repo/scripts/"
printf '[versions]\nkotlin = "2.5.0"\nksp = "2.3.13"\nandroidGradlePlugin = "9.5.1"\nktlint = "14.2.0"\nkotlinxCoroutines = "1.11.0"\n' > "$repo/gradle/libs.versions.toml"
printf 'pokoVersion=0.23.2\n' > "$repo/gradle.properties"
cat > "$repo/scripts/ownership-checks.sh" <<'STUB'
#!/usr/bin/env bash
echo "ownership $* kotlin=$(sed -n 's/^kotlin = "\(.*\)"/\1/p' gradle/libs.versions.toml)" >> "$STUB_OUT/calls"
case "${STUB_RED:-}" in *plugin*) [ "$1" = --prepare ] && { echo "e: file:///Plugin.kt:3:1 unresolved reference 'FirFoo'"; exit 1; } ;; esac
exit 0
STUB
cat > "$repo/gradlew" <<'STUB'
#!/usr/bin/env bash
echo "gradlew $* kotlin=$(sed -n 's/^kotlin = "\(.*\)"/\1/p' gradle/libs.versions.toml) ksp=$(sed -n 's/^ksp = "\(.*\)"/\1/p' gradle/libs.versions.toml) poko=$(sed -n 's/^pokoVersion=//p' gradle.properties)" >> "$STUB_OUT/calls"
for r in ${STUB_RED:-}; do case " $* " in *"$r"*) echo "e: file:///A.kt:1:1 [$r] broke"; exit 1 ;; esac; done
case " $* " in *updateKotlinAbi*) if [ -n "${STUB_ABI:-}" ]; then mkdir -p m/api/macos; echo "public final fun gone()" > m/api/macos/m.api; fi ;; esac
exit 0
STUB
chmod +x "$repo/gradlew" "$repo/scripts/ownership-checks.sh" "$repo/scripts/kotlin-next.sh"
mkdir -p "$repo/m/api/macos"
echo "public final fun old()" > "$repo/m/api/macos/m.api"
git -C "$repo" init -q && git -C "$repo" add -A && git -C "$repo" -c user.name=t -c user.email=t@t commit -qm base
export STUB_OUT="$tmp/out" KOTLIN_NEXT_HOME="$tmp/home" KOTLIN_NEXT_MAVEN="file://$fake" KOTLIN_NEXT_GOOGLE="file://$fake" KOTLIN_NEXT_PORTAL="file://$fake"
export KOTLIN_NEXT_GRADLE_ARGS="--quiet"
mkdir "$STUB_OUT"
run() { out="$("$repo/scripts/kotlin-next.sh" "$@" 2>&1)"; rc=$?; }

export STUB_RED="compileKotlinJs jvmAllocationC1Test"
run
check "a red step does not stop the others: all seven rows, exit 1" "$([ $rc -eq 1 ] && [ "$(grep -cE '^(plugin|poko|ownership|compile|abi|jvmtest|alloc) ' <<<"$out")" = 7 ] && echo 0 || echo 1)"
check "the red steps are named with their first error" "$(grep -E '^compile +RED' <<<"$out" | grep -q 'compileKotlinJs' && grep -E '^alloc +RED' <<<"$out" | grep -q 'jvmAllocationC1Test' && echo 0 || echo 1)"
check "the green steps stay green" "$(grep -qE '^jvmtest +green' <<<"$out" && grep -qE '^ownership +green' <<<"$out" && echo 0 || echo 1)"
check "the newest above 2.5.0 is Beta1 (not the dev build) and the matching versions are written" "$(grep -q 'gradlew .*kotlin=2.5.20-Beta1 ksp=2.3.16 poko=0.23.2' "$STUB_OUT/calls" && grep -q 'ownership --prepare kotlin=2.5.20-Beta1' "$STUB_OUT/calls" && echo 0 || echo 1)"
check "the repository itself keeps its Kotlin, and the throwaway checkout is gone" "$(grep -q 'kotlin = "2.5.0"' "$repo/gradle/libs.versions.toml" && [ -z "$(ls "$KOTLIN_NEXT_HOME/work" 2>/dev/null)" ] && [ -z "$(git -C "$repo" status --porcelain)" ] && echo 0 || echo 1)"
before="$(wc -l < "$STUB_OUT/calls")"
run
check "the same version at the same commit does nothing" "$([ $rc -eq 0 ] && grep -q 'was tried already' <<<"$out" && [ "$(wc -l < "$STUB_OUT/calls")" = "$before" ] && echo 0 || echo 1)"

unset STUB_RED
run --force --version 2.5.20-Beta1 --steps plugin,ownership
check "all green: exit 0" "$([ $rc -eq 0 ] && echo 0 || echo 1)"
export STUB_RED=plugin
run --force --steps plugin,ownership
check "the plugin does not build: red, and the ownership step still has its own row" "$([ $rc -eq 1 ] && grep -qE '^plugin +RED .*FirFoo' <<<"$out" && grep -qE '^ownership +' <<<"$out" && echo 0 || echo 1)"
export STUB_RED=":outcome:compileKotlinJvm"
run --force
check "Poko does not load: poko is red, the compilations go on without it, abi/jvmtest/alloc say n/a" "$([ $rc -eq 1 ] && grep -qE '^poko +RED' <<<"$out" && grep -qE '^ownership +green' <<<"$out" && grep -qE '^compile +green' <<<"$out" && [ "$(grep -cE '^(abi|jvmtest|alloc) +n/a' <<<"$out")" = 3 ] && grep -q 'gradlew --quiet --continue --init-script .*kotlin-next-no-poko.init.gradle compileKotlinJvm' "$STUB_OUT/calls" && echo 0 || echo 1)"
unset STUB_RED
export STUB_ABI=1
run --force --steps abi
check "an ABI difference is red and named" "$([ $rc -eq 1 ] && grep -q 'public final fun gone' "$KOTLIN_NEXT_HOME"/logs/*/abi.log && echo 0 || echo 1)"
unset STUB_ABI

echo "public final fun other()" > "$repo/m/api/macos/m.api"
git -C "$repo" -c user.name=t -c user.email=t@t commit -qam "next commit"
run --steps plugin
check "a new commit is tried again" "$([ $rc -eq 0 ] && grep -q '^plugin' <<<"$out" && echo 0 || echo 1)"

meta "$fake/org/jetbrains/kotlin/kotlin-gradle-plugin" 2.4.0 2.5.0
run --force
check "nothing newer than 2.5.0: exit 0 and nothing runs" "$([ $rc -eq 0 ] && grep -q 'nothing newer' <<<"$out" && echo 0 || echo 1)"
export KOTLIN_NEXT_MAVEN="file://$tmp/nowhere"
run --force
check "no answer from Maven: exit 2" "$([ $rc -eq 2 ] && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" = 0 ]

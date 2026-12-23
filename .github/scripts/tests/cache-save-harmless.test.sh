#!/usr/bin/env bash
# A step that only saves a cache never decides a job's result. Run 51101032438's "K/N iOS simulator" passed every test and went red in "Save
# the PR's Gradle build cache": the key's hashFiles('**/*.gradle.kts') walked the build output for 120 s and failed, on a branch the cache is off for.
#   1. Every actions/cache/save step, and every call of pr-build-cache, build-store and natives-store, is continue-on-error. Not native-deps-freshness.yaml: filling the
#      caches is that workflow's whole work, so there a failed save has to be seen.
#   2. No step that runs a test task is continue-on-error by way of this rule, or of any other.
#   3. pr-build-cache decides whether it is on before it computes anything, hashes git's index and not the tree, and says it when it fails.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="${CACHE_SAVE_ROOT:-$here/../../..}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
scan() { python3 -I - "$1" <<'PY'
import glob, os, re, sys
root = sys.argv[1]; bad = []; saves = 0
TEST = re.compile(r":?\b\w*(?:Test|Tests)\b")
def is_test_run(text):
    """A Gradle call that names a test task (compile, link and class tasks run nothing; a *MeasureTest prints a table and gates nothing)."""
    return any(not re.match(r"(link|compile|ksp|process|\w*MeasureTest$)", t.strip(":").split(":")[-1]) for l in text.split("\n") if re.search(r"gradlew|gradle-retry\.sh", l)
               for t in re.findall(r"(?<![\w/.*'-]):?[\w:-]*(?:Test)\b(?![\w./*])", l))
for p in sorted(glob.glob(root + "/.github/workflows/*.yaml") + glob.glob(root + "/.github/actions/*/action.y*ml")):
    ls = open(p).read().split("\n")
    for s, l in enumerate(ls):
        if not re.match(r"\s*- (name|uses|if|id|run|shell):", l): continue
        ind = len(l) - len(l.lstrip()); e = s + 1
        while e < len(ls) and (not ls[e].strip() or len(ls[e]) - len(ls[e].lstrip()) > ind): e += 1
        b = "\n".join(x for x in ls[s:e] if not x.lstrip().startswith("#"))
        soft = re.search(r"^\s*(- )?continue-on-error: true\b", b, re.M)
        where = f"{os.path.relpath(p, root)}:{s + 1}"
        if (re.search(r"uses: actions/cache/save@", b) and not p.endswith("native-deps-freshness.yaml")) or re.search(r"uses: \./\.github/actions/(pr-build-cache|build-store|natives-store)\b", b):
            saves += 1
            if not soft: bad.append(where + " saves a cache and can turn the job red")
        elif soft and is_test_run(b):
            bad.append(where + " runs tests and is continue-on-error")
print("\n".join(bad) if bad else f"ok {saves}")
PY
}
out="$(scan "$root")"
check "no cache save decides a job, no test step is soft ($out)" "$(case "$out" in "ok "[1-9]*) echo 0 ;; *) echo 1 ;; esac)"
act="$root/.github/actions/pr-build-cache/action.yml"
code="$(grep -v '^ *#' "$act")"
check "pr-build-cache does not hash the tree" "$(grep -q 'hashFiles' <<<"$code" && echo 1 || echo 0)"
check "it decides first whether it is on, and only then computes the key" "$(python3 -I - "$act" <<'PY'
import re, sys
t = open(sys.argv[1]).read()
on, scope = t.find("id: on\n"), t.find("id: scope\n")
print(0 if 0 < on < scope and "if: steps.on.outputs.enabled == 'true'" in t[scope:scope + 80] and "build-definition-hash.sh" in t[scope:] else 1)
PY
)"
check "a failure is said in a warning" "$(grep -A3 'if: failure()' <<<"$code" | grep -q '::warning' && echo 0 || echo 1)"

tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/r/.github"; cp -R "$root/.github/workflows" "$root/.github/actions" "$tmp/r/.github/"
sed -i.bak '/continue-on-error: true # a save never decides the job/d' "$tmp/r/.github/workflows/build-apple.yaml"
check "RED CASE: a save without it is named" "$(scan "$tmp/r" | grep -q 'build-apple.yaml:.*can turn the job red' && echo 0 || echo 1)"
cp "$root/.github/workflows/build-apple.yaml" "$tmp/r/.github/workflows/"
printf 'jobs:\n  a:\n    steps:\n      - name: x\n        continue-on-error: true\n        run: ./gradlew :tcp:jvmTest\n' >"$tmp/r/.github/workflows/soft.yaml"
check "RED CASE: a soft test step is named" "$(scan "$tmp/r" | grep -q 'soft.yaml:4 runs tests' && echo 0 || echo 1)"

# The hash: the same before and after a build, moved by a build script, not by a source file.
mkdir -p "$tmp/g/gradle/wrapper" "$tmp/g/m/build"; ( cd "$tmp/g" && git init -q . && touch gradle/libs.versions.toml gradle.properties gradle/wrapper/gradle-wrapper.properties build.gradle.kts m/build.gradle.kts m/A.kt && git add . )
h() { GITHUB_WORKSPACE="$tmp/g" "$root/.github/scripts/build-definition-hash.sh"; }
a="$(h)"; echo x >"$tmp/g/m/build/x.gradle.kts"; echo y >"$tmp/g/m/A.kt"; git -C "$tmp/g" add m/A.kt
check "build output and sources leave the hash" "$([ -n "$a" ] && [ "$(h)" = "$a" ] && echo 0 || echo 1)"
echo z >"$tmp/g/m/build.gradle.kts"; git -C "$tmp/g" add m/build.gradle.kts
check "a build script moves it" "$([ "$(h)" != "$a" ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"; [ "$fail" -eq 0 ]

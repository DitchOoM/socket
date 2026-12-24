#!/usr/bin/env bash
# The browser lane (browser-tests.yaml) counts: no continue-on-error in it, alpha.yaml's `validate` waits for its success, and what a browser
# cannot run is left out in the build (file's Node tests), not by a skip at run time. A planted fault of each kind in a copy must turn this red.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="${BROWSER_ROOT:-$here/../../..}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1 ($3)"; fail=$((fail + 1)); fi; }

verdict() { # <browser-tests.yaml> <alpha.yaml> <file/build.gradle.kts>
python3 -I - "$1" "$2" "$3" <<'PY'
import re, sys
code = lambda t: "\n".join(l for l in t.split("\n") if not l.lstrip().startswith("#"))
b, a, f = (code(open(p).read()) for p in sys.argv[1:4])
bad = []
if "continue-on-error" in re.sub(r"continue-on-error: true # an upload hiccup[^\n]*", "", b):
    bad.append("the browser job or a step of it continues on error")
if "|| true" in b:
    bad.append("a browser step ends in || true")
v = re.search(r"\n  validate:\n(.*?)(?=\n  [a-z0-9-]+:\n)", a, re.S)
if not v or not re.search(r"needs: \[[^\]]*browser-tests", v[1]) or "needs.browser-tests.result == 'success'" not in v[1]:
    bad.append("validate does not wait for the success of browser-tests")
if not re.search(r'tasks\.named<[^>]*KotlinJsTest>\("jsBrowserTest"\)\s*\{\s*filter\.excludeTestsMatching\("com\.ditchoom\.file\.Node\*"\)', f):
    bad.append("file's jsBrowserTest does not exclude com.ditchoom.file.Node* in the build")
if ":file:jsBrowserTest" not in b:
    bad.append("the lane no longer runs :file:jsBrowserTest")
print("; ".join(bad) if bad else "ok")
PY
}
v="$(verdict "$root/.github/workflows/browser-tests.yaml" "$root/.github/workflows/alpha.yaml" "$root/file/build.gradle.kts")"
check "the browser lane counts and file's Node tests are excluded in the build" "$([ "$v" = ok ] && echo 0 || echo 1)" "$v"

tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
plant() { # <what> <file: b|a|f> <python expression on t>
  cp "$root/.github/workflows/browser-tests.yaml" "$tmp/b"; cp "$root/.github/workflows/alpha.yaml" "$tmp/a"; cp "$root/file/build.gradle.kts" "$tmp/f"
  python3 -I - "$tmp/$2" "$3" <<'PY' || { check "planted: $1" 1 "the plant did not apply"; return; }
import sys
t = open(sys.argv[1]).read()
u = eval(sys.argv[2])
assert u != t
open(sys.argv[1], "w").write(u)
PY
  v="$(verdict "$tmp/b" "$tmp/a" "$tmp/f")"
  check "planted fault is caught: $1 -> ${v:0:90}" "$([ "$v" != ok ] && echo 0 || echo 1)" "still green"
}
plant "the job continues on error again" b 't.replace("    runs-on: ubuntu-24.04\n", "    runs-on: ubuntu-24.04\n    continue-on-error: true\n")'
plant "the test step ends in || true" b 't.replace("--continue --no-configuration-cache\n", "--continue --no-configuration-cache || true\n")'
plant "validate stops waiting for the lane" a 't.replace(" && needs.browser-tests.result == \x27success\x27", "")'
plant "validate no longer needs the lane" a 't.replace("needs: [plan, build-linux, build-apple, browser-tests]", "needs: [plan, build-linux, build-apple]")'
plant "file's Node tests run in the browser again" f 't.replace("com.ditchoom.file.Node*", "com.ditchoom.file.Nothing*")'

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]

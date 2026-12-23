#!/usr/bin/env bash
# A test task with forkEvery = 1 starts a JVM for every class file it is handed, also for one its filter then drops: a filter that starts
# with `*` cannot rule a class out before it is loaded. :quic-quiche:mainThreadSafetyTest had one class to run and started 614 JVMs (run
# 51093711410); the four quiche JVM legs of run 51086429594 ended at their time limit. Such a task names its classes with include("**/...class").
# A function that sets forkEvery = 1 for the tasks it configures names them itself, in its own body: then no task can forget it.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="${FORK_ROOT:-$here/../../..}"
scan() {
  python3 -I - "$@" <<'PY'
import re, sys
bad, seen = [], 0
def blocks(t, start):
    """The brace block that opens at or after `start`."""
    i = t.index("{", start); d = 0
    for k in range(i, len(t)):
        d += (t[k] == "{") - (t[k] == "}")
        if d == 0: return t[i:k + 1]
    return t[i:]
CHOOSES = r'(?<![\w.])include\("\*\*/[^"]+\.class"\)'
def function(t, at):
    """The name and the body of the innermost function declared around `at`, or None."""
    found = None
    for f in re.finditer(r'\bfun\s+[\w.]*?(\w+)\(', t):
        if f.start() > at: break
        i, d = f.end(), 1
        while d: d += (t[i] == "(") - (t[i] == ")"); i += 1
        if not re.match(r'[^={]*\{', t[i:]): continue
        body = blocks(t, i)
        if t.index("{", i) < at < t.index("{", i) + len(body): found = (f[1], body)
    return found
for path in sys.argv[1:]:
    t = "\n".join(re.sub(r"(^|\s)//.*", "", l) for l in open(path).read().split("\n"))
    for m in re.finditer(r'forkEvery\s*=\s*1\b', t):
        seen += 1
        fn = function(t, m.start())
        if fn:
            if not re.search(CHOOSES, fn[1]): bad.append(f"{path}: {fn[0]}() sets forkEvery = 1 and does not choose its classes by file name")
            continue
        regs = [r for r in re.finditer(r'(?:register|named)<Test>\("(\w+)"\)', t) if r.start() < m.start()]
        if not regs: bad.append(f"{path}: forkEvery = 1 outside a named test task"); continue
        name = regs[-1][1]
        conf = [blocks(t, r.end()) for r in re.finditer(r'(?:register|named)<Test>\("%s"\)\s*\{|\b%s\.configure\s*\{' % (name, name), t) for r in [re.compile(r"").match(t, r.end() - 1)]]
        if not any(re.search(CHOOSES, c) for c in conf):
            bad.append(f"{path}: {name} has forkEvery = 1 and does not choose its classes by file name")
print("\n".join(bad) if bad else f"ok {seen}")
PY
}
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
files=(); while IFS= read -r f; do files+=("$root/$f"); done < <(git -C "$root" ls-files 'build.gradle.kts' '*/build.gradle.kts' 'build-logic/**/*.kts')
out="$(scan "${files[@]}")"
check "every task with a JVM per class selects its classes by file name ($out)" "$(case "$out" in "ok "[1-9]*) echo 0 ;; *) echo 1 ;; esac)"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
sed 's/include("\*\*\/\*MainThreadSafety\*.class")//' "$root/build.gradle.kts" >"$tmp/build.gradle.kts"
out="$(scan "$tmp/build.gradle.kts")"
check "RED CASE: without the include the task is named" "$(grep -q 'mainThreadSafetyTest has forkEvery = 1' <<<"$out" && echo 0 || echo 1)"
sed '/include("\*\*\/\*AllocationTest.class")/d' "$root/http3/build.gradle.kts" >"$tmp/build.gradle.kts"
out="$(scan "$tmp/build.gradle.kts")"
check "RED CASE: without the include the function is named" "$(grep -q 'configureHttp3Gate() sets forkEvery = 1' <<<"$out" && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"; [ "$fail" -eq 0 ]

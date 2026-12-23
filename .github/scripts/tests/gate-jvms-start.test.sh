#!/usr/bin/env bash
#
# The JVM of every allocation and timing gate is started, with that gate's arguments, on each OS before anything is compiled there
# (`gateJvmsStart`, root build.gradle.kts), and again by the gate itself. On Windows a JVM that could not start ran no gate for 78 minutes.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
pass=0 fail=0
check() { if [ "$2" -eq 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }

got="$(python3 -I - "$root" <<'PY'
import re, sys
root = sys.argv[1]
def jobs(path):
    text = open(f"{root}/.github/workflows/{path}").read()
    body = text[text.index("\njobs:") + 1:]
    parts = re.split(r"\n(?=  [A-Za-z0-9_-]+:\n)", body)
    return {p.strip().split(":")[0]: p for p in parts[1:]}
def steps(job):
    return re.split(r"\n(?=      - )", job)
for path, os in (("build-linux.yaml", "linux"), ("review.yaml", "windows"), ("build-apple.yaml", "macos")):
    found = []
    for name, job in jobs(path).items():
        at = [i for i, s in enumerate(steps(job)) if re.search(r"^\s+run: .*\bgateJvmsStart\b", s, re.M)]
        if not at: continue
        step = steps(job)[at[0]]
        early = not any(re.search(r"^\s+run:.*\b(compile\w+|jvmTestClasses|\w*Test)\b", s, re.M) for s in steps(job)[:at[0]])
        found.append((os in re.search(r"runs-on: (.*)", job).group(1) or (os == "linux" and "ubuntu" in job), early,
                      "continue-on-error" not in step, "21,25" in step))
    print(os, "found" if found else "missing", *("yes" if ok else "no" for ok in (found[0] if found else (0, 0, 0, 0))))
build = open(f"{root}/build.gradle.kts").read()
print("gate-itself", "yes" if re.search(r'if \(name in probeFreeTasks\) \{\s+doFirst\(.*?startsGateJvm\(', build, re.S) else "no")
PY
)"
line() { printf '%s\n' "$got" | grep "^$1 "; }
for os in linux windows macos; do
  read -r _ found where early hard both <<<"$(line $os)"
  check "$os: a job starts the gates' JVMs" "$([ "$found" = found ] && [ "$where" = yes ] && echo 0 || echo 1)"
  check "$os: before anything is compiled or tested" "$([ "$early" = yes ] && echo 0 || echo 1)"
  check "$os: a JVM that does not start is red" "$([ "$hard" = yes ] && echo 0 || echo 1)"
  [ "$os" != windows ] || check "windows: on JDK 21 and 25, so a quick run checks both" "$([ "$both" = yes ] && echo 0 || echo 1)"
done
check "each gate starts its JVM itself before its tests" "$([ "$(line gate-itself)" = "gate-itself yes" ] && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]

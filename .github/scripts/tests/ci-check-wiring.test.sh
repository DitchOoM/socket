#!/usr/bin/env bash
# .github/ci-check-wiring.txt names where each check runs; .github/scripts/ci-check-wiring.py is red when one is lost. Proof that the
# list holds: take the repository's workflows, remove the lines of ONE entry from its job, and the check must name that entry. A line
# lost in a merge, or a renamed job, therefore cannot turn a check off unseen.
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
script="$root/.github/scripts/ci-check-wiring.py"
wiring="$root/.github/ci-check-wiring.txt"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; echo "$out" | tail -5 | sed 's/^/    /'; fail=$((fail + 1)); fi; }

out="$(python3 -I "$script" 2>&1)"; rc=$?
check "every check of the list is wired as it says" "$([ $rc -eq 0 ] && echo 0 || echo 1)"

# The jobs the list names must also be the ones that exist in a copy that has been changed: one mutation per entry.
python3 -I - "$root" "$wiring" "$tmp" "$script" <<'PY'
import os, re, shutil, subprocess, sys
root, wiring, tmp, script = sys.argv[1:5]
rows = [[p.strip() for p in l.rstrip("\n").split(" | ")] for l in open(wiring) if l.strip() and not l.lstrip().startswith("#")]
def mutate(workflow, job, text, how):
    d = os.path.join(tmp, "w")
    shutil.rmtree(d, ignore_errors=True)
    shutil.copytree(os.path.join(root, ".github", "workflows"), d)
    p = os.path.join(d, workflow)
    head, body = open(p).read().split("\njobs:\n", 1)
    out, current = [], None
    for line in body.split("\n"):
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if m:
            current = m.group(1)
            if how == "rename" and current == job:
                line = f"  {job}-renamed:"
        elif current == job and how == "remove" and text in line and not line.strip().startswith("#"):
            continue
        out.append(line)
    open(p, "w").write(head + "\njobs:\n" + "\n".join(out))
    return d
bad = 0
for check, workflow, job, text in rows:
    for how in ("remove", "rename"):
        d = mutate(workflow, job, text, how)
        r = subprocess.run([sys.executable, "-I", script, "--wiring", wiring, "--workflows", d], capture_output=True, text=True)
        lost = f"LOST {check}:" in r.stdout
        if r.returncode == 1 and lost:
            print(f"ok: {how} of '{check}' is named")
        else:
            bad += 1
            print(f"FAIL: {how} of '{check}' is not named (exit {r.returncode})")
sys.exit(1 if bad else 0)
PY
rc=$?; [ $rc -eq 0 ] || fail=$((fail + 1))
out=""

printf 'a check | no-such.yaml | job | text\n' > "$tmp/one.txt"
out="$(python3 -I "$script" --wiring "$tmp/one.txt" 2>&1)"; rc=$?
check "a workflow that does not exist is lost" "$([ $rc -eq 1 ] && grep -q 'no-such.yaml does not exist' <<<"$out" && echo 0 || echo 1)"
printf '# nothing\n' > "$tmp/none.txt"
out="$(python3 -I "$script" --wiring "$tmp/none.txt" 2>&1)"; rc=$?
check "an empty list is red" "$([ $rc -eq 1 ] && echo 0 || echo 1)"

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]

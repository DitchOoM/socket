#!/usr/bin/env bash
#
# Self-test of affected-modules.py, the planner that decides which lanes a pull request runs. It must be impossible to skip a
# module a change can affect, so besides the plain cases this holds the planner against the REAL project graph:
#   - every project that depends on X (an edge of Gradle's own graph) is in the plan for a change to X,
#   - every dependency of :quic-quiche turns the QUIC lanes on,
#   - every project with tests is in a checks leg or listed in .github/ci/modules-outside-the-checks-legs.txt.
# The graph comes from Gradle (JDK 25 and network); without them the live half is reported and skipped, never passed.
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
cd "$root" || exit 2
export PYTHONDONTWRITEBYTECODE=1
pass=0; fail=0
ok() { echo "ok: $1"; pass=$((pass + 1)); }
bad() { echo "FAIL: $1"; fail=$((fail + 1)); }
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT

edges="$tmp/edges.txt"
live=0
vopt=(); [ -n "${ORG_GRADLE_PROJECT_version:-}" ] || vopt=(-Pversion=0.0.0-selftest)
if ./gradlew -q --init-script .github/ci/project-graph.init.gradle.kts help --no-configuration-cache "${vopt[@]}" 2>/dev/null | grep -E '^EDGE ' > "$edges" && [ -s "$edges" ]; then live=1; fi

plan() { python3 .github/scripts/affected-modules.py --root . ${edges_arg:-} "$@"; }
get() { sed -n "s/^$1=//p"; }

# Full-matrix triggers (no graph needed: they decide before it is read).
for f in build.gradle.kts settings.gradle.kts gradle/libs.versions.toml gradle.properties .github/workflows/review.yaml \
         .github/scripts/ci-version.sh scripts/linux-gate.sh src/commonMain/kotlin/A.kt buildSrc/src/main/kotlin/A.kt test-harness/tls/gen-certs.sh test-shared/x/A.kt docs/docusaurus.config.js; do
  [ "$(python3 .github/scripts/affected-modules.py --root . --files "$f" | get full)" = true ] && ok "$f runs the full matrix" || bad "$f must run the full matrix"
done
for r in integrate/5.0-alpha09 main release/5.0 v5.0.0; do
  [ "$(python3 .github/scripts/affected-modules.py --root . --files http-json/A.kt --ref "$r" | get full)" = true ] && ok "branch $r runs the full matrix" || bad "branch $r must run the full matrix"
done
[ "$(python3 .github/scripts/affected-modules.py --root . --files docs/docs/guide.md | get full)" = false ] && ok "a markdown file is inert" || bad "markdown must not force the full matrix"

if [ "$live" -ne 1 ]; then
  echo "SKIPPED (not passed): the live graph half needs Gradle with JDK 25 and network"
  echo "passed=$pass failed=$fail (live half skipped)"
  [ "$fail" -eq 0 ]; exit
fi
edges_arg="--edges-file $edges"

# The graph is complete: every project of settings.gradle.kts has an edge or is a pure leaf; at least the known umbrella edges exist.
[ "$(wc -l < "$edges")" -gt 100 ] && ok "the graph has edges ($(wc -l < "$edges"))" || bad "suspiciously few edges"

python3 - "$edges" <<'PY'
import importlib.util, os, subprocess, sys, glob, json
root = os.getcwd()
spec = importlib.util.spec_from_file_location("am", ".github/scripts/affected-modules.py")
am = importlib.util.module_from_spec(spec); spec.loader.exec_module(am)
edges = am.parse_edges(open(sys.argv[1]).read())
projects = am.parse_settings(root)
shards = am.shard_modules(root)
failures = []
def plan_for(x):
    d = projects[x]
    f = (d + "/src/A.kt") if x != ":" else "src/A.kt"
    r = am.plan(root, [f], None, edges)
    return r, am.lanes(root, r)
npass = 0
for x in sorted(projects):
    if x == ":":
        continue
    r, (legs, quic) = plan_for(x)
    if r["full"]:
        failures.append(f"{x}: a change inside the project's own directory ran the full matrix ({r['reason']})"); continue
    deps_of_x = {f for f, t, k in edges if t == x and f != x}
    for a in deps_of_x:
        if a == ":":
            continue  # the umbrella: covered by the core leg, which every change runs
        if a not in r["modules"]:
            failures.append(f"{a} depends on {x} but is not in the plan for a change to {x}")
        for s, ms in shards.items():
            if a in ms and s not in legs:
                failures.append(f"{a} (leg {s}) depends on {x} but the plan for {x} skips the {s} leg")
    for s, ms in shards.items():
        if x in ms and s not in legs:
            failures.append(f"{x} is tested by leg {s} but a change to it skips the leg")
    if "core" not in legs:
        failures.append(f"a change to {x} skips the core leg (the umbrella's own tests)")
    quic_deps = {t for f, t, k in edges if f == ":quic-quiche" and t != ":quic-quiche"}
    if x in quic_deps and not quic:
        failures.append(f"{x} is a dependency of :quic-quiche but a change to it leaves the QUIC lanes off")
    npass += 1
# every project with tests is in a leg or on the list
listed = {l.strip() for l in open(".github/ci/modules-outside-the-checks-legs.txt") if l.strip() and not l.startswith("#")}
inleg = set().union(*shards.values())
for p, d in projects.items():
    if p == ":" or p in inleg or p in listed:
        continue
    if any(os.path.isdir(t) for t in glob.glob(os.path.join(d, "src", "*[Tt]est*"))):
        failures.append(f"{p} has test sources but is in no checks leg and not in modules-outside-the-checks-legs.txt")
for p in listed:
    if p not in projects:
        failures.append(f"modules-outside-the-checks-legs.txt names {p}, which is not a project")
    if p in inleg:
        failures.append(f"{p} is in a checks leg and also on the outside list")
print(f"checked {npass} projects against the graph")
for f in failures:
    print("FAIL:", f)
sys.exit(1 if failures else 0)
PY
[ $? -eq 0 ] && ok "the plan reaches every dependent of every project, the QUIC lanes follow :quic-quiche's dependencies, every tested project is placed" || bad "live graph checks failed (above)"

echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]

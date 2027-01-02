#!/usr/bin/env bash
# The Windows JVM job runs the JVM tests of every module settings.gradle.kts names (23 of them had no Windows run until 2026-12), except the ones
# left out below, each with its reason; and compiles :udp's beside the other modules' while the DLL is built. The settings file and the
# module folders are read, so a new module, or one that gets its first test, is red here until it runs on Windows or has a reason not to.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
wf="${REVIEW_WORKFLOW:-$here/../../workflows/review.yaml}"
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }
job="$(python3 -I - "$wf" <<'PY'
import re, sys
m = re.search(r"\n  build-windows:\n(.*?)(?=\n  [a-z0-9-]+:\n)", open(sys.argv[1]).read(), re.S)
print("\n".join(l for l in (m.group(1) if m else "").split("\n") if not l.lstrip().startswith("#")))
PY
)"
grep -qF 'run: ./gradlew ${{ matrix.tasks }} --continue' <<<"$job"; check "the Windows test step runs its leg's tasks" $?
# Every leg is four jobs (rest, tcp, gates, quic) in the full run, the plain leg in the quick one too: together they run what the one call ran, each task once, :quic-quiche's finalizers named or left out by name.
said="$(python3 -I - "$wf" "${SETTINGS_FILE:-$here/../../../settings.gradle.kts}" "$here/../../.." <<'PY'
import json, os, re, sys
t = open(sys.argv[1]).read()
QUIC = "loads the QUIC library, and has not run on Windows yet; :quic-quiche:jvmTest is the QUIC run of this job"
BENCH = "a benchmark: never published, no gate anywhere"
TOOL = "a tool for developers and CI on Linux and macOS, never published"
LEFT_OUT = {
    ":http3": QUIC, ":webtransport": QUIC, ":webtransport-testkit": QUIC, ":testsuite": QUIC,
    ":quic-quiche-sim": "its library is built for macOS and Linux only, and never published",
    ":benchmark-soak": BENCH, ":benchmark-native": BENCH, ":benchmark-onebrc": BENCH,
    ":quic-trace-tools": TOOL, ":hprof-suspended": TOOL,
}
bad = []
settings = "\n".join(l for l in open(sys.argv[2]).read().split("\n") if not l.lstrip().startswith("//"))
settings = re.sub(r'for \(host in listOf\(([^)]*)\)\) \{\s*include\("([^"]*)\$host"\)\s*\}',
                  lambda f: "".join(f'include("{f[2]}{h}")\n' for h in re.findall(r'"([^"]+)"', f[1])), settings)
modules = re.findall(r'\binclude\("([^"]+)"\)', settings)
if len(modules) != len(re.findall(r"\binclude\(", settings)) or any("$" in m for m in modules): bad.append("an include of settings.gradle.kts this test cannot read")
where = dict(re.findall(r'project\("([^"]+)"\)\.projectDir = file\("([^"]+)"\)', settings))
def task(module):
    # The module's JVM test task, or none where it has no test source a JVM runs (Android's and the native ones are not).
    src = os.path.join(sys.argv[3], where.get(module, module.strip(":").replace(":", "/")), "src")
    for folder, name in (("test", "test"), ("jvmTest", "jvmTest"), ("commonJvmTest", "jvmTest"), ("commonTest", "jvmTest"), ("engineTest", "jvmTest")):
        if any(f.endswith((".kt", ".java")) for _, _, files in os.walk(os.path.join(src, folder)) for f in files): return f"{module}:{name}"
tested = {m: task(m) for m in modules if task(m)}
bad += [f"{m} is left out here and " + ("has no JVM test" if m in modules else "is no module") for m in LEFT_OUT if m not in tested]
m = re.search(r"include: \$\{\{ fromJSON\(needs\.mode\.outputs\.mode == 'quick' && '(\[.*?\])' \|\| '(\[.*?\])'\) \}\}", t)
gates = {":quic-quiche:" + g for g in ("coreAllocationTest", "jvmAllocationC1Test", "timingSensitiveTest")}
want = {":jvmTest"} | {name for m, name in tested.items() if m not in LEFT_OUT} | gates
for name, legs in (("quick", json.loads(m[1])), ("full", json.loads(m[2]))):
    # Every leg (the plain one, the JFR ring, the JDK 21 one) is four jobs; together they run what one call ran, each task once:
    # :quic-quiche's finalizers named in `gates` and left out by name in `quic`, :tcp's tests in `tcp` alone.
    groups = {}
    for l in legs: groups.setdefault((l["jfr"], l["launcher"]), []).append(l)
    for key, group in groups.items():
        ran = []
        if sorted(l["part"] for l in group) != ["gates", "quic", "rest", "tcp"]: bad.append(f"{name} {key}: the parts are " + " ".join(sorted(l["part"] for l in group)))
        for l in group:
            w = l["tasks"].split()
            x = {w[i + 1] for i, a in enumerate(w) if a == "-x"}
            ran += [a for i, a in enumerate(w) if a != "-x" and (i == 0 or w[i - 1] != "-x")]
            if ":quic-quiche:jvmTest" in w and not gates <= x: bad.append(f"{name} {key}: the quic job would run the gates again")
        if sorted(ran) != sorted(want):
            twice = sorted({a for a in ran if ran.count(a) > 1}); missing = sorted(want - set(ran)); extra = sorted(set(ran) - want)
            bad.append(f"{name} {key}: left out {missing}, in two parts {twice}, not a test task of this job {extra}")
print("; ".join(bad) or "ok")
PY
)"; [ "$said" = ok ]; check "every leg's four jobs run each module's JVM tests once, or the module is left out by name ($said)" $?
grep -E '^\s+run: \./gradlew :compileTestKotlinJvm .*:udp:compileTestKotlinJvm ' <<<"$job" >/dev/null; check "the compile step builds :udp's tests while the DLL is built" $?
grep -q "continue-on-error: true" <<<"$job"; check "the job stays continue-on-error" $?
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]

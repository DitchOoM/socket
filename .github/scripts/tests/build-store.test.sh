#!/usr/bin/env bash
# The build store (.github/scripts/build-store.py, actions build-store and natives-store) hands compile outputs and quiche natives from
# one run to later ones. What must hold: only runs of this repository fill it, nothing that is published reads it, no test or check
# result can enter it, every problem ends in a cold build, and the natives' key moves with their inputs and with nothing else.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
py="$root/.github/scripts/build-store.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0 fail=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; pass=$((pass + 1)); else echo "FAIL: $1"; fail=$((fail + 1)); fi; }

# 1. Trust: a fake gh answers with artifacts of a fork, of dependabot, of another workflow, of another event, expired ones, and good ones.
cat >"$tmp/gh" <<'GH'
#!/usr/bin/env python3
import json, os, re, sys
path = sys.argv[2]
if os.environ.get("FAKE_GH") == "down":
    sys.exit("HTTP 502")
runs = {
    1: dict(event="push", head_branch="ci/x"),
    2: dict(event="pull_request", head_branch="fork-branch", head_repository={"id": 99}),
    3: dict(event="pull_request", head_branch="dependabot/gradle/x"),
    4: dict(event="push", head_branch="main", path=".github/workflows/other.yaml"),
    5: dict(event="pull_request_target", head_branch="main"),
    6: dict(event="workflow_dispatch", head_branch="mine"),
    7: dict(event="push", head_branch="ci/y", actor={"login": "dependabot[bot]"}),
}
def art(name, i, created, expired=False, claimed=7):
    r = runs[i]
    return dict(name=name, expired=expired, digest="sha256:x", created_at=created, size_in_bytes=5_000_000,
                workflow_run=dict(id=i, head_branch=r["head_branch"], head_repository_id=r.get("head_repository", {}).get("id", 7) if claimed == 7 else claimed))
if path == "repos/o/r":
    print(json.dumps({"id": 7}))
elif "/actions/artifacts?name=" in path:
    name = re.search(r"name=([^&]+)", path)[1]
    a = {
        "store-gradle-linux-checks-jvm": [art(name, 2, "2026-03"), art(name, 3, "2026-04"), art(name, 4, "2026-05"), art(name, 5, "2026-06"), art(name, 7, "2026-07"), art(name, 1, "2026-01")],
        "store-gradle-linux-link": [art(name, 1, "2026-09"), art(name, 6, "2026-01")],
        "store-gradle-linux-abi": [art(name, 1, "2026-09", expired=True)],
        # The list claims this repository, the run itself says it is a fork's: the run decides.
        "store-gradle-linux-native": [dict(art(name, 2, "2026-03"), workflow_run=dict(id=2, head_branch="x", head_repository_id=7))],
    }.get(name, [])
    print(json.dumps({"artifacts": a}))
else:
    i = int(path.rsplit("/", 1)[1])
    r = dict(repository={"id": 7}, head_repository={"id": 7}, path=".github/workflows/review.yaml", head_sha="a" * 40, actor={"login": "me"})
    r.update(runs[i])
    print(json.dumps(r))
GH
chmod +x "$tmp/gh"
out="$(PATH="$tmp:$PATH" GITHUB_REPOSITORY=o/r STORE_BRANCH=mine GITHUB_STEP_SUMMARY="$tmp/summary" python3 -I "$py" lookup 2>"$tmp/err")"
get() { jq -r --arg k "$1" '.[$k] // "none"' <<<"$out"; }
check "a fork, dependabot, another workflow and pull_request_target are passed over for an older trusted run ($(get linux-checks-jvm))" "$([ "$(get linux-checks-jvm)" = 1 ] && echo 0 || echo 1)"
check "the run's own branch wins over a newer run of another ($(get linux-link))" "$([ "$(get linux-link)" = 6 ] && echo 0 || echo 1)"
check "an expired artifact is no hit" "$([ "$(get linux-abi)" = none ] && echo 0 || echo 1)"
check "the run's head repository decides, not the artifact list" "$([ "$(get linux-native)" = none ] && echo 0 || echo 1)"
check "the summary names the run and says COLD for a lane without one" "$(grep -q 'actions/runs/6' "$tmp/summary" && grep -q 'linux-abi | \*\*COLD' "$tmp/summary" && echo 0 || echo 1)"
# The nearest sources win: a repository with an old commit on the run's own branch, the parent branch's commit after a merge, and this commit.
g() { git -C "$tmp/repo" -c user.name=t -c user.email=t@example.invalid "$@"; }
mkdir -p "$tmp/repo/src" "$tmp/repo/.github" "$tmp/near"
g init -q; echo 1 >"$tmp/repo/src/a"; g add src/a; g commit -qm old; old="$(g rev-parse HEAD)"
echo 2 >"$tmp/repo/src/a"; echo 2 >"$tmp/repo/src/b"; g add src; g commit -qm merged; merged="$(g rev-parse HEAD)"
echo 3 >"$tmp/repo/src/c"; echo x >"$tmp/repo/.github/w"; g add src .github; g commit -qm now
near="$(python3 -I - "$py" "$tmp/repo" "$old" "$merged" <<'PY'
import importlib.util, os, sys
py, repo, old, merged = sys.argv[1:]
os.environ["BUILD_STORE_ROOT"] = repo
spec = importlib.util.spec_from_file_location("bs", py); bs = importlib.util.module_from_spec(spec); spec.loader.exec_module(bs)
gone = "f" * 40
def art(i, branch, sha, created): return dict(name="n", expired=False, digest="d", created_at=created, size_in_bytes=1, workflow_run=dict(id=i, head_branch=branch, head_sha=sha, head_repository_id=7))
arts = []
run = lambda i, b, s: dict(repository={"id": 7}, head_repository={"id": 7}, path=bs.WORKFLOW, event="push", head_branch=b, head_sha=s, actor={"login": "me"}, conclusion="cancelled" if b == "mine" else "success")
bs.api = lambda path: {"artifacts": arts}
def pick(*a):
    arts[:] = a
    return bs.find("n", "o/r", 7, "mine", {x["workflow_run"]["id"]: run(x["workflow_run"]["id"], x["workflow_run"]["head_branch"], x["workflow_run"]["head_sha"]) for x in a})["run"]
print(pick(art(1, "mine", old, "2026-02"), art(2, "parent", merged, "2026-01"), art(3, "other", gone, "2026-09")),
      pick(art(1, "other", merged, "2026-02"), art(2, "mine", merged, "2026-01")), pick(art(3, "other", gone, "2026-09")), *(getattr(bs, "distance", lambda _: "-")(c) for c in (merged, old)))
PY
)"
check "the run with the nearest sources wins over this branch's older one, then this branch, and an unknown commit still counts ($near)" "$([ "$near" = "2 2 3 1 3" ] && echo 0 || echo 1)"
down="$(PATH="$tmp:$PATH" FAKE_GH=down GITHUB_REPOSITORY=o/r python3 -I "$py" lookup 2>"$tmp/err")"
rc=$?
check "GitHub not answering: exit 0, no lane, and a warning" "$([ $rc = 0 ] && [ "$(jq -r '."linux-checks-jvm" // "none"' <<<"$down")" = none ] && grep -q '::warning' "$tmp/err" && echo 0 || echo 1)"

# 2. Nothing that is published reads or fills the store, and every saving lane is listed and saves only after its compile succeeded.
res="$(python3 -I - "$root" "$py" <<'PY'
import glob, importlib.util, os, re, sys
root, py = sys.argv[1:3]
spec = importlib.util.spec_from_file_location("bs", py); bs = importlib.util.module_from_spec(spec); spec.loader.exec_module(bs)
wf = {os.path.basename(p): "\n".join(l for l in open(p).read().split("\n") if not l.lstrip().startswith("#")) for p in glob.glob(root + "/.github/workflows/*.yaml")}
bad = []
for f, t in wf.items():
    if f != "review.yaml" and re.search(r"^ +store:[ \t]*\S", t, re.M):
        bad.append(f"{f} passes a store")
    if f not in ("review.yaml", "build-linux.yaml", "build-apple.yaml") and re.search(r"BUILD_STORE|actions/build-store|actions/natives-store|build-store\.py", t):
        bad.append(f"{f} uses the build store")
for f in ("alpha.yaml", "merged.yaml", "release.yaml", "publish-to-central.yaml"):
    if re.search(r"\bstore:|store-gradle|store-natives|build-store|natives-store", wf[f], re.I):
        bad.append(f"{f} names the store: what is published is compiled fresh")
for f in ("build-linux.yaml", "build-apple.yaml"):
    if not re.search(r'\n      store:\n        description: [^\n]*\n        required: false\n        default: ""\n', wf[f]):
        bad.append(f"{f}: the store input must default to empty")
    if wf[f].count("BUILD_STORE: ${{ inputs.store }}") != 1:
        bad.append(f"{f}: BUILD_STORE must come from the input alone")
saved = set()
for f in ("build-linux.yaml", "build-apple.yaml", "review.yaml"):
    t = wf[f]
    for m in re.finditer(r"      - name: Hand compile outputs on to later runs\n((?:        [^\n]*\n)*)", t):
        s = m.group(1); lane = re.search(r"lane: (.*)", s)[1]
        c = re.search(r"steps\.(\w+)\.outcome == 'success'", s)
        if not c or f"id: {c[1]}\n" not in t:
            bad.append(f"{f}: {lane} is saved without its compile step's success")
        if "shard.slug" in lane: saved |= {"linux-checks-jvm", "linux-checks-jvm-http", "linux-checks-js", "linux-checks-android"}
        elif "slug" in lane: saved |= {"linux-slow-http3", "linux-slow-http-tunnel", "linux-slow-jdk17-udp", "linux-slow-jdk17-file-nm", "linux-slow-retained-tcp", "linux-slow-retained-quic"}
        elif "storeLane" in lane: saved |= set(re.findall(r'storeLane: "([^"]+)"', t))
        else: saved.add(lane)
if saved != set(bs.LANES):
    bad.append("LANES and the saving lanes differ: " + " ".join(sorted(saved ^ set(bs.LANES))))
# 3. The allow list of task types, applied to every Gradle call of the job through init.d.
act = open(root + "/.github/actions/build-store/action.yml").read()
if 'cp scripts/gate-build-cache.init.gradle "$home/init.d/' not in act:
    bad.append("the action does not install the allow list")
init = open(root + "/scripts/gate-build-cache.init.gradle").read()
allow = re.search(r"allowed = task\.name ==~ /(.*)/", init)[1]
deny = re.search(r"task\.name ==~ /(\(\?i\).*)/", init)[1]
if "AbstractTestTask" not in init or "if (!allowed || evidence)" not in init or "doNotCacheIf" not in init:
    bad.append("the allow list lost its test-task or evidence rule")
ok = lambda n: re.fullmatch(allow, n) and not re.fullmatch(deny, n)
for n in "compileKotlinJvm compileTestKotlinIosSimulatorArm64 cinteropQuicheLinuxX64 linkDebugTestMacosArm64 kspKotlinJvm kspCommonMainKotlinMetadata generateBuildInfo".split():
    if not ok(n): bad.append(f"{n} should be storable")
for n in "jvmTest jvmAllocationTest jvmAllocationC1Test linuxX64Test iosSimulatorArm64Test testDebugUnitTest lincheckTest mainThreadSafetyTest releaseMeasureTest ktlintCheck runKtlintCheckOverCommonMainSourceSet checkKotlinAbi apiCheck verifyRuntimeGraph checkDocSamples checkSplitPackages publishToMavenLocal".split():
    if ok(n): bad.append(f"{n} must never be stored")
print("; ".join(bad) if bad else "ok")
PY
)"
check "publishing never touches the store; lanes, conditions and allow list hold ($res)" "$([ "$res" = ok ] && echo 0 || echo 1)"

# 4. stage keeps what was read or added and drops the rest.
d="$tmp/bc"; mkdir -p "$d"
a=$(printf 'a%.0s' {1..32}); b=$(printf 'b%.0s' {1..32}); c=$(printf 'c%.0s' {1..32})
echo one >"$d/$a"; echo two >"$d/$b"; echo x >"$d/build-cache-1.lock"
python3 -I "$py" restored "$d" "$tmp/list" >/dev/null
cat "$d/$a" >/dev/null; echo three >"$d/$c"
said="$(python3 -I "$py" stage "$d" "$tmp/list" | tr '\n' ' ')"
check "stage hands on the read and the new entry, not the unused one or the lock ($said)" "$([ "$(cd "$d" && ls | tr '\n' ' ')" = "$a $c " ] && echo 0 || echo 1)"
python3 -I "$py" restored "$d" "$tmp/list" >/dev/null
python3 -I "$py" stage "$d" "$tmp/list" >/dev/null
check "a file system without access times keeps everything" "$([ "$(ls "$d" | wc -l | tr -d ' ')" = 2 ] && echo 0 || echo 1)"

# 5. The natives' key.
git clone -q --shared --no-tags "$root" "$tmp/co" 2>/dev/null && cp "$root/.github/workflows/"build-*.yaml "$tmp/co/.github/workflows/"
k() { BUILD_STORE_ROOT="$tmp/co" python3 -I "$py" key "$1"; }
k0="$(k linux)"
check "the two hosts have different keys" "$([ -n "$k0" ] && [ "$k0" != "$(k apple)" ] && echo 0 || echo 1)"
kt="$(cd "$tmp/co" && git ls-files 'udp-natives/*.kt' 'quic-quiche/src/commonMain/*.kt' | head -1)"
echo "// x" >>"$tmp/co/$kt"; echo "# x" >>"$tmp/co/README.md"
check "a Kotlin or documentation change leaves the key ($kt)" "$([ "$(k linux)" = "$k0" ] && echo 0 || echo 1)"
native="$(cd "$tmp/co" && git ls-files 'udp-natives/*.c' 'udp-natives/*.h' 'udp-natives/src/*' | grep -v '\.kt$' | head -1)"
echo "/* x */" >>"$tmp/co/$native"; k1="$(k linux)"
check "a native source change moves it ($native)" "$([ "$k1" != "$k0" ] && echo 0 || echo 1)"
echo "// x" >>"$tmp/co/tcp-natives/build.gradle.kts"; k2="$(k linux)"
check "a natives module's build file moves it" "$([ "$k2" != "$k1" ] && echo 0 || echo 1)"
sed -i.bak 's/CARGO_PROFILE_RELEASE_LTO=fat/CARGO_PROFILE_RELEASE_LTO=thin/' "$tmp/co/.github/workflows/build-linux.yaml"
check "a flag in the natives job moves it" "$([ "$(k linux)" != "$k2" ] && echo 0 || echo 1)"
echo "passed=$pass failed=$fail"
[ "$fail" -eq 0 ]

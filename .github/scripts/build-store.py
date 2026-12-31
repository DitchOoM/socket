#!/usr/bin/env python3
"""The build store: compile outputs and quiche natives kept as run ARTIFACTS, so a run of any branch can take them from an earlier one.

Why not actions/cache: a cache belongs to its branch (plus the base and the default branch). Every ci/<name> branch is new and main is
the 4.x code, so run 51093711410 executed 5,142 compile tasks and took 160 from a cache. Artifacts have no branch scope and do not count
against the repository's 10 GB of caches.

  build-store.py key linux|apple              digest of everything that decides what that `natives` job uploads
  build-store.py lookup [--out FILE]          one lookup per run: which earlier run holds each lane's artifact, as one JSON object
  build-store.py restored <cache dir> <list>  after a restore: note what came, and set its access times back so `stage` sees what is read
  build-store.py stage <cache dir> <list>     keep what this job stored or read, delete the rest; prints entries= and mb=

What is trusted (lookup): an artifact whose run belongs to THIS repository by id (head_repository, never a name in the artifact), whose
workflow is review.yaml, started by a push, a dispatch or a pull request from this repository, and not by dependabot. A fork's run has
another head_repository, so it can never fill the store. alpha.yaml and merged.yaml pass no `store` input and so neither read nor write:
what is published is compiled fresh (build-store.test.sh).
What is stored: scripts/gate-build-cache.init.gradle, installed for every Gradle call of the job, lets only compile, cinterop, link, KSP and
generate tasks use the build cache. A Gradle entry is named by the hash of its task's inputs, so one that does not fit is never used.
"""
import hashlib, json, os, re, subprocess, sys, time

ROOT = os.environ.get("BUILD_STORE_ROOT") or os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
WORKFLOW = ".github/workflows/review.yaml"
EVENTS = ("push", "workflow_dispatch", "pull_request")
# Every lane that saves (build-store.test.sh compares this list with the workflows).
LANES = (
    "linux-checks-jvm", "linux-checks-jvm-http", "linux-checks-js", "linux-checks-android", "linux-gates", "linux-slow-http3", "linux-slow-http-tunnel", "linux-slow-jdk17-udp", "linux-slow-jdk17-file-nm", "linux-slow-retained-tcp", "linux-slow-retained-quic", "linux-quiche-jvm", "linux-native", "linux-link", "linux-link-arm64", "linux-abi",
    "linux-publish", "apple-ios-sim", "apple-ios-sim-quiche", "apple-ios-sim-http", "apple-tvos-sim", "apple-watchos-sim", "apple-abi", "apple-ilp32",
    "apple-link", "apple-link-quic", "apple-publish", "windows-jvm",
)


def key(host):
    """The quiche digest CI always keyed its natives on, plus what else the `natives` job turns into uploads: the qnet, tcpnat, simulation
    and diagnostic modules' build files and native sources, and the text of the job itself (toolchains, flags, runner image)."""
    wf = {"linux": "build-linux.yaml", "apple": "build-apple.yaml"}[host]
    text = open(os.path.join(ROOT, ".github/workflows", wf)).read()
    job = re.search(r"\n  natives:\n.*?(?=\n  [a-z0-9-]+:\n)", text, re.S)
    if not job:
        sys.exit(f"build-store: no natives job in {wf}")
    env = {k: v for k, v in os.environ.items() if k != "GITHUB_OUTPUT"}
    digest = subprocess.run(["bash", os.path.join(ROOT, ".github/scripts/quiche-native-inputs.sh")], capture_output=True, text=True, env=env)
    if digest.returncode or not digest.stdout.strip():
        sys.exit("build-store: quiche-native-inputs.sh failed: " + digest.stderr)
    # Comments, step names and what a failed save does change no byte that is built.
    code = "\n".join(l for l in job.group(0).split("\n") if l.strip() and not re.match(r"\s*(#|- name:|continue-on-error:)", l))
    h = hashlib.sha256(f"build-store-v1 {host}\n{digest.stdout.strip()}\n{code}\n".encode())
    listed = subprocess.run(
        ["git", "-C", ROOT, "ls-files", "-z", "--", "udp-natives", "tcp-natives", "quic-quiche-sim", "quic-quiche-diag", "build-logic",
         ".github/actions/rust-toolchain", ".github/actions/android-ndk", ".github/actions/xcode", ".github/actions/setup-jdk",
         ".github/scripts/win-rwlock-selftest.sh", ".github/scripts/assert-windows-abort-reporter.sh"],
        capture_output=True, check=True).stdout.decode().split("\0")
    files = sorted(f for f in listed if f and not re.search(r"/src/\w*Test/|/api/|\.md$", f)
                   and not (f.endswith(".kt") and not f.startswith("build-logic")))
    if len(files) < 10:
        sys.exit(f"build-store: only {len(files)} native inputs found; refusing a key that hashes less than it should")
    for f in files:
        with open(os.path.join(ROOT, f), "rb") as fh:
            h.update(f"{f} {hashlib.sha256(fh.read()).hexdigest()}\n".encode())
    return h.hexdigest()[:16]


def api(path):
    r = subprocess.run(["gh", "api", path], capture_output=True, text=True)
    if r.returncode:
        raise RuntimeError(r.stderr.strip()[:300] or f"gh api {path} failed")
    return json.loads(r.stdout)


def trusted(run, repo_id):
    return ((run.get("head_repository") or {}).get("id") == repo_id
            and (run.get("repository") or {}).get("id") == repo_id
            and str(run.get("path", "")).split("@")[0] == WORKFLOW
            and run.get("event") in EVENTS
            and not str(run.get("head_branch") or "").startswith("dependabot/")
            and (run.get("actor") or {}).get("login") != "dependabot[bot]")


UNKNOWN = 10**9  # a commit this checkout does not hold (a deleted branch): after every one that can be compared
DISTANCE = {}


def distance(sha):
    """How many files that are compiled or configure the build differ between that run's commit and this one. The branch says nothing about
    it: run 51177129035 took its own branch's old entries from before a merge, not the parent branch's from after it, and recompiled the merge."""
    if sha not in DISTANCE:
        r = subprocess.run(["git", "-C", ROOT, "diff", "--name-only", "--no-renames", str(sha), "HEAD", "--", ".", ":!.github", ":!docs", ":!*.md"],
                           capture_output=True, text=True, env={**os.environ, "GIT_NO_LAZY_FETCH": "1"}) if re.fullmatch(r"[0-9a-f]{40}", sha or "") else None
        DISTANCE[sha] = len(r.stdout.splitlines()) if r and r.returncode == 0 else UNKNOWN
    return DISTANCE[sha]


def find(name, repo, repo_id, branch, runs):
    """The artifact of this name from the trusted run whose sources are nearest to this commit; among equals this branch's, then the newest."""
    found = [a for a in api(f"repos/{repo}/actions/artifacts?name={name}&per_page=50")["artifacts"]
             if a["name"] == name and not a["expired"] and a.get("digest")
             and (a.get("workflow_run") or {}).get("head_repository_id") == repo_id]
    found.sort(key=lambda a: a["created_at"], reverse=True)
    found.sort(key=lambda a: (distance(a["workflow_run"].get("head_sha")), a["workflow_run"].get("head_branch") != branch))
    for a in found[:10]:
        rid = a["workflow_run"]["id"]
        if rid not in runs:
            runs[rid] = api(f"repos/{repo}/actions/runs/{rid}")
        if trusted(runs[rid], repo_id):
            return {"run": rid, "mb": round(a["size_in_bytes"] / 1e6), "branch": runs[rid]["head_branch"], "sha": runs[rid]["head_sha"][:10],
                    "files": distance(a["workflow_run"].get("head_sha"))}
    return None


def lookup():
    repo, branch = os.environ["GITHUB_REPOSITORY"], os.environ.get("STORE_BRANCH", "")
    names = {"natives-linux": "store-natives-linux-" + key("linux"), "natives-apple": "store-natives-apple-" + key("apple")}
    names.update({lane: "store-gradle-" + lane for lane in LANES})
    out, rows, runs = {"on": True}, [], {}
    out["natives-linux-name"], out["natives-apple-name"] = names["natives-linux"], names["natives-apple"]
    try:
        repo_id = api(f"repos/{repo}")["id"]
    except Exception as e:
        print(f"::warning title=Build store::no lookup possible, every lane builds cold: {e}", file=sys.stderr)
        repo_id = None
    for lane, name in names.items():
        hit = None
        if repo_id is not None:
            try:
                hit = find(name, repo, repo_id, branch, runs)
            except Exception as e:
                print(f"::warning title=Build store::{lane}: the lookup failed, this lane builds cold: {e}", file=sys.stderr)
        if hit:
            out[lane] = hit["run"]
            rows.append(f"| {lane} | [{hit['run']}](https://github.com/{repo}/actions/runs/{hit['run']}) | {hit['branch']} | {hit['sha']} | {hit['files'] if hit['files'] != UNKNOWN else 'unknown'} | {hit['mb']} |")
        else:
            rows.append(f"| {lane} | **COLD**: nothing stored | | | | |")
            print(f"::notice title=Build store::{lane} starts COLD, no trusted run holds {name}", file=sys.stderr)
    summary = ["## Build store", "", "Where each lane takes its compile outputs from (tests are never stored):", "",
               "| Lane | From run | Branch | Commit | Files that differ | MB |", "|---|---|---|---|---:|---:|", *rows, ""]
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        open(os.environ["GITHUB_STEP_SUMMARY"], "a").write("\n".join(summary))
    print("\n".join(summary), file=sys.stderr)
    return json.dumps(out, separators=(",", ":"))


def entries(d):
    return {n: os.path.join(d, n) for n in (os.listdir(d) if os.path.isdir(d) else []) if re.fullmatch(r"[0-9a-f]{32,}", n)}


OLD = 946684800  # 2000-01-01: any later access time means that Gradle read the entry


def restored(d, listing):
    es = entries(d)
    for p in es.values():
        os.utime(p, (OLD, time.time()))
    open(listing, "w").write("\n".join(sorted(es)))
    print(f"restored {len(es)} entries, {sum(os.path.getsize(p) for p in es.values()) // 1_000_000} MB")


def stage(d, listing):
    before = set(open(listing).read().split()) if os.path.exists(listing) else set()
    es = entries(d)
    new = {n for n in es if n not in before}
    read = {n for n in es if n in before and os.stat(es[n]).st_atime > OLD + 86400}
    # A file system that keeps no access times says that nothing was read: then keep everything.
    keep = new | (read if read else before)
    for n in os.listdir(d) if os.path.isdir(d) else []:
        p = os.path.join(d, n)
        if n not in keep and os.path.isfile(p):
            os.remove(p)
    mb = sum(os.path.getsize(es[n]) for n in keep if n in es) // 1_000_000
    print(f"entries={len(keep & set(es))}\nmb={mb}\nnew={len(new)}\nread={len(read)}\nunused={len(before - read)}")


if __name__ == "__main__":
    a = sys.argv[1:]
    if a[:1] == ["key"] and len(a) == 2:
        print(key(a[1]))
    elif a[:1] == ["lookup"]:
        r = lookup()
        print(r)
        if os.environ.get("GITHUB_OUTPUT"):
            open(os.environ["GITHUB_OUTPUT"], "a").write(f"store={r}\n")
    elif a[:1] == ["restored"] and len(a) == 3:
        restored(a[1], a[2])
    elif a[:1] == ["stage"] and len(a) == 3:
        stage(a[1], a[2])
    else:
        sys.exit(__doc__)

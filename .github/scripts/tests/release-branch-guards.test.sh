#!/usr/bin/env bash
#
# integrate/4.30.x publishes 4.30.1 and nothing else: the checks that keep that true. Reads the workflow files only (python3
# stdlib), so it also runs on the Linux runner that executes every .github/scripts test.
#   * merged.yaml and release.yaml start only by workflow_dispatch: no push, pull_request, pull_request_target, schedule,
#     release, workflow_run or other event can start a publish;
#   * merged.yaml refuses any ref but integrate/4.30.x and expects exactly 4.30.1; release.yaml completes or cancels only 4.30.1;
#   * every job that reads the signing / Maven Central secrets sets `environment: release`;
#   * every `uses:` of another repository is a commit hash, and every actions/checkout sets persist-credentials: false;
#   * docs.yaml has no `release` trigger (a published release must not redeploy the documentation), and no workflow pushes a
#     harness image tagged latest.
set -uo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
exec python3 -I - "$root" <<'PY'
import glob, os, re, sys
root = sys.argv[1]
wf = os.path.join(root, ".github", "workflows")
fails = []

def read(name):
    with open(os.path.join(wf, name)) as f:
        return f.read()

def check(ok, what):
    print(("ok   " if ok else "FAIL ") + what)
    if not ok:
        fails.append(what)

def triggers(text):
    m = re.search(r"^on:\n((?:[ \t].*\n|\n)*)", text, re.M)
    block = m.group(1) if m else ""
    return set(re.findall(r"^  ([a-z_]+):", block, re.M))

for name in ("merged.yaml", "release.yaml"):
    check(triggers(read(name)) == {"workflow_dispatch"}, f"{name}: starts only by workflow_dispatch (found {sorted(triggers(read(name)))})")

merged = read("merged.yaml")
check('"$REF" != "refs/heads/integrate/4.30.x"' in merged, "merged.yaml: refuses any ref but refs/heads/integrate/4.30.x")
check('expected-version: "4.30.1"' in merged, "merged.yaml: expects exactly version 4.30.1")
check("group: deploy-4.30.x" in merged and "cancel-in-progress: false" in merged, "merged.yaml: its own concurrency group, never main's deploy group (a 5.0 alpha publish is not queued behind or replaced by this run)")
check("needs.check-release.result == 'success'" in merged, "merged.yaml: finalize needs a successful check-release")
check("publish-harness-images" not in merged and ":latest" not in merged, "merged.yaml: pushes no harness image and no latest tag")
rel = read("release.yaml")
check(rel.count('"$VERSION" != "4.30.1"') == 2 and rel.count('refs/heads/integrate/4.30.x') == 2, "release.yaml: complete and cancel each accept only 4.30.1 from integrate/4.30.x")

def job_blocks(text):
    parts = re.split(r"^  ([A-Za-z0-9_-]+):\n", text.split("\njobs:\n", 1)[1] if "\njobs:\n" in text else "", flags=re.M)
    return {parts[i]: parts[i + 1] for i in range(1, len(parts) - 1, 2)}

secret = re.compile(r"secrets\.(GPG_KEY_CONTENTS|SIGNING_PASSWORD|MAVEN_CENTRAL_USERNAME|MAVEN_CENTRAL_PASSWORD)")
seen = 0
for path in sorted(glob.glob(os.path.join(wf, "*.yaml"))):
    name = os.path.basename(path)
    text = open(path).read()
    for job, body in job_blocks(text).items():
        if secret.search(body):
            seen += 1
            check(re.search(r"^    environment: release\b", body, re.M) is not None, f"{name}: job {job} reads publishing secrets and sets environment: release")
check(seen >= 3, f"found the jobs that read publishing secrets (publish, complete-release, cancel-release): {seen}")
check(secret.search(merged) is None or "secrets: inherit" in merged, "merged.yaml: passes the secrets by inherit, never by name")

unpinned = []
no_persist = []
for path in sorted(glob.glob(os.path.join(root, ".github", "**", "*.y*ml"), recursive=True)):
    lines = open(path).read().split("\n")
    for i, l in enumerate(lines):
        m = re.match(r"^(\s*)(- )?uses: ([^\s@]+)@(\S+)", l)
        if not m or m.group(3).startswith("."):
            continue
        if not re.fullmatch(r"[0-9a-f]{40}", m.group(4)):
            unpinned.append(f"{os.path.relpath(path, root)}:{i + 1}")
        if m.group(3) == "actions/checkout":
            ind = len(m.group(1)) + (2 if m.group(2) else 0)
            j, ok = i + 1, False
            while j < len(lines) and (lines[j].strip() == "" or len(lines[j]) - len(lines[j].lstrip()) >= ind) and not re.match(r"^\s*- ", lines[j]):
                if "persist-credentials: false" in lines[j]:
                    ok = True
                j += 1
            if not ok:
                no_persist.append(f"{os.path.relpath(path, root)}:{i + 1}")
check(not unpinned, f"every uses: of another repository is a commit hash {unpinned[:5]}")
check(not no_persist, f"every actions/checkout sets persist-credentials: false {no_persist[:5]}")
check("release" not in triggers(read("docs.yaml")), "docs.yaml: a published release does not redeploy the documentation")

sys.exit(1 if fails else 0)
PY

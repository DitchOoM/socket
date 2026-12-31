#!/usr/bin/env python3
"""The interop gate's pinned runner and peer images (test-harness/quic-interop/peer-images.json).

The runner is vendored (test-harness/quic-interop/runner): github.com/quic-interop/quic-interop-runner went
private on 2026-12-12 and every nightly cell failed at its `git clone`. pins.json names the commit the copy was
taken from ("runner") and the git tree id of the copy ("runnerTree", the id Software Heritage also keys that
commit's directory by), which apply checks before it rewrites anything.

  apply <pins.json> <runner dir>    rewrites a copy of the vendored runner's implementations file and docker-compose.yml so
                                    every peer, the simulator and the iperf endpoint run the image a digest names
  resolve <pins.json> <runner dir>  re-resolves every tag of the runner's implementations file and docker-compose.yml
                                    to its registry digest and rewrites pins.json with them
  tree <runner dir>                 prints the git tree id of the directory, to set "runnerTree" when the vendored copy is
                                    replaced

apply fails on a peer the runner offers that pins.json does not name, so a new peer is pinned before it runs. A pin
with a "held" entry ({"image": <ref@digest>, "why": ...}) runs that image instead of the runner's, and resolve leaves
it as it is: a held peer is re-pinned by hand once its upstream is fixed.
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.request

ACCEPT = ", ".join([
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
])
# The images docker-compose.yml names itself, by the key their pin has in pins.json.
COMPOSE_IMAGES = {"simulator": "martenseemann/quic-network-simulator", "iperf": "martenseemann/quic-interop-iperf-endpoint"}


def implementations_file(runner):
    for name in ("implementations_quic.json", "implementations.json"):
        path = os.path.join(runner, name)
        if os.path.exists(path):
            return path
    sys.exit(f"no implementations file in {runner}")


def tree_id(runner):
    """The git tree id of a directory's files (ignore rules do not apply), without touching a repository of its own."""
    with tempfile.TemporaryDirectory() as scratch:
        env = dict(os.environ, GIT_INDEX_FILE=os.path.join(scratch, "index"))
        subprocess.run(["git", "init", "--quiet", "--bare", scratch], check=True, capture_output=True)
        base = ["git", "--git-dir", scratch, "--work-tree", os.path.abspath(runner)]
        subprocess.run(base + ["add", "--all", "--force", "."], check=True, capture_output=True, env=env, cwd=runner)
        return subprocess.run(base + ["write-tree"], check=True, capture_output=True, text=True, env=env).stdout.strip()


def pinned(tag, digest):
    """An image reference that names its tag for the reader and its digest for docker."""
    return f"{tag}@{digest}"


def with_init(compose):
    """The server and client services run under docker's init process (compose `init: true`).

    `docker compose up --abort-on-container-exit --timeout 10` stops the other containers with SIGTERM when the first one
    exits, and SIGKILLs a container still running after 10 s. An endpoint image whose entrypoint is not a signal handler
    (a script or an interpreter that runs as PID 1) never sees that SIGTERM: the kernel drops a signal with no handler sent
    to PID 1 of a container. Every test of such a peer's server then waits the full 10 s and ends with exit code 137. The
    init process is PID 1 and forwards the signal to the entrypoint, which is no longer PID 1, so the signal has its default
    action. An endpoint that handles SIGTERM (ours flushes its key log, then exits 0) handles it as before."""
    for service in ("server", "client"):
        anchor = f"    container_name: {service}\n"
        if compose.count(anchor) != 1:
            sys.exit(f"docker-compose.yml no longer has exactly one service named {service}")
        compose = compose.replace(anchor, anchor + "    init: true\n")
    return compose


COPY_LOGS_ANCHOR = '        self._copy_logs("server", server_log_dir)\n'
KEEP_CONTAINER_LOGS = COPY_LOGS_ANCHOR + """        # The stream above can lack what an endpoint wrote just before the first container exited; Docker has all of it.
        for name, log_dir_of in (("client", client_log_dir), ("server", server_log_dir)):
            problem = container_log.save(name, log_dir_of.name)
            if problem:
                logging.info("Saving the %s container's log failed: %s", name, problem)
"""


def with_container_logs(interop):
    """After `docker compose up` returns, each endpoint's whole log is read from Docker and kept as <endpoint dir>/container.log.

    `up --abort-on-container-exit` streams the endpoints' output into output.txt and stops following when the first container
    exits, so a line written in the last milliseconds (nginx's "quic no available client ids for new path", about 30 ms before
    our client gave up) can be missing there. The stopped container still has it (test-harness/quic-interop/container_log.py)."""
    if interop.count(COPY_LOGS_ANCHOR) != 1:
        sys.exit("interop.py no longer copies the server's logs exactly once")
    interop = interop.replace(COPY_LOGS_ANCHOR, KEEP_CONTAINER_LOGS)
    return interop.replace("import testcases_quic\n", "import container_log\nimport testcases_quic\n", 1)


FIRST_REBIND = "--first-rebind=1s --rebind-freq=5s"


def with_later_first_rebind(cases):
    """The rebinding tests move the client 2 s into the simulation instead of 1 s. A client that starts on a busy machine sends its
    first Initial 0.9 to 1.0 s in, so the move fell inside the handshake, which RFC 9000 section 9 does not let a client do and which peers
    answer by closing (mvfst: "Migration not allowed during handshake", run 52990848407, three of three) or by staying at the old
    address (nginx, run 52964322393). The download is 10 MB at 10 Mbit/s, over 8 s, so the moves at 2 s and 7 s are both inside it."""
    if cases.count(FIRST_REBIND) != 1:
        sys.exit("testcases_quic.py no longer names the first rebinding's time once")
    return cases.replace(FIRST_REBIND, FIRST_REBIND.replace("=1s", "=2s"))


def apply(pins_path, runner):
    pins = json.load(open(pins_path))
    tree = tree_id(runner)
    if tree != pins["runnerTree"]:
        sys.exit(f"the runner directory is tree {tree}, the pins name {pins['runnerTree']} (commit {pins['runner']})")
    path = implementations_file(runner)
    impl = json.load(open(path))
    missing = sorted(set(impl) - set(pins["images"]))
    if missing:
        sys.exit(f"the runner offers peers with no pinned image: {missing}; run quic-interop-pins.py resolve")
    for name, entry in impl.items():
        pin = pins["images"][name]
        if entry["image"] != pin["tag"]:
            sys.exit(f"{name}: the runner names {entry['image']}, the pin was resolved from {pin['tag']}")
        # A held peer runs an image of our own build in place of the runner's, until its upstream is fixed.
        entry["image"] = pin["held"]["image"] if "held" in pin else pinned(pin["tag"], pin["digest"])
    json.dump(impl, open(path, "w"), indent=2)
    compose_path = os.path.join(runner, "docker-compose.yml")
    compose = open(compose_path).read()
    for key, image in COMPOSE_IMAGES.items():
        pin = pins["compose"][key]
        if f"image: {image}\n" not in compose:
            sys.exit(f"docker-compose.yml no longer names {image}")
        compose = compose.replace(f"image: {image}\n", f"image: {pinned(pin['tag'], pin['digest'])}\n")
    compose = with_init(compose)
    open(compose_path, "w").write(compose)
    interop_path = os.path.join(runner, "interop.py")
    patched = with_container_logs(open(interop_path).read())
    open(interop_path, "w").write(patched)
    cases_path = os.path.join(runner, "testcases_quic.py")
    moved = with_later_first_rebind(open(cases_path).read())
    open(cases_path, "w").write(moved)
    shutil.copyfile(os.path.join(os.path.dirname(os.path.abspath(pins_path)), "container_log.py"), os.path.join(runner, "container_log.py"))
    for name in sorted(impl):
        print(f"{name}: {impl[name]['image']}")
    for key, pin in sorted(pins["compose"].items()):
        print(f"{key}: {pinned(pin['tag'], pin['digest'])}")


def split(ref):
    last = ref.split("/")[-1]
    name, tag = (ref.rsplit(":", 1) if ":" in last else (ref, "latest"))
    first = name.split("/")[0]
    if "." in first or ":" in first:
        return first, name[len(first) + 1:], tag
    return "registry-1.docker.io", name if "/" in name else "library/" + name, tag


def token(registry, repo):
    if registry == "registry-1.docker.io":
        url = f"https://auth.docker.io/token?service=registry.docker.io&scope=repository:{repo}:pull"
    elif registry == "ghcr.io":
        url = f"https://ghcr.io/token?scope=repository:{repo}:pull"
    else:
        url = f"https://{registry}/v2/token?scope=repository:{repo}:pull"
    with urllib.request.urlopen(url, timeout=30) as r:
        answer = json.load(r)
    return answer.get("token") or answer["access_token"]


def digest(ref):
    registry, repo, tag = split(ref)
    request = urllib.request.Request(f"https://{registry}/v2/{repo}/manifests/{tag}", method="HEAD")
    request.add_header("Accept", ACCEPT)
    request.add_header("Authorization", "Bearer " + token(registry, repo))
    with urllib.request.urlopen(request, timeout=30) as r:
        return r.headers["Docker-Content-Digest"]


def resolve(pins_path, runner):
    pins = json.load(open(pins_path))
    impl = json.load(open(implementations_file(runner)))
    held = {name: pin for name, pin in pins["images"].items() if "held" in pin}
    pins["images"] = {
        name: held.get(name) or {"tag": entry["image"], "digest": digest(entry["image"])} for name, entry in sorted(impl.items())
    }
    pins["compose"] = {
        key: {"tag": f"{image}:latest", "digest": digest(f"{image}:latest")} for key, image in sorted(COMPOSE_IMAGES.items())
    }
    open(pins_path, "w").write(json.dumps(pins, indent=2) + "\n")


def main(argv):
    if len(argv) == 3 and argv[1] == "tree":
        print(tree_id(argv[2]))
    elif len(argv) == 4 and argv[1] in ("apply", "resolve"):
        {"apply": apply, "resolve": resolve}[argv[1]](argv[2], argv[3])
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv)

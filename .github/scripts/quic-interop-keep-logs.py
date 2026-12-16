#!/usr/bin/env python3
"""Keeps the whole log directory of every interop test that failed or whose result differs from its expectation.

Usage: quic-interop-keep-logs.py <expectations.json> <results dir> <logs root> <out dir> [--direction=<prefix>] [--peer=<peer>]
                                 [--cap-mib=<n>] [--min-free-mib=<n>]

The runner leaves <logs>/<server>_<client>/<test>/ for each test: both endpoints' output, qlogs, key logs and the simulator's
captures, beside its own output.txt. Every <direction>__<peer>.json (and its .retry and .repeat-N) in <results dir> is read, and
a test that did not succeed, or whose result is not the one expectations.json expects, has its directory (and the retry's)
packed into <out dir>/<direction>__<peer>/<test>.tar.gz. A test that passed as expected keeps nothing.

A pack holds at most <cap> MiB of file bytes (default 256; the gzip is smaller). Files go in by value to a reader of the failure:
output.txt and the other text logs first, then qlogs, then key logs, then captures, smallest first; the first file that does not fit is cut
to the room left (a capture cut mid-way still opens), every later one is left out, and CUT.txt in the pack lists each, with a loud line
on stderr. A pack is not written while the out dir's disk has less than <min-free> MiB free (default 2048), and says so the same way.
The packet ledger is in <direction>__<peer>.evidence.json, which the results dir already keeps.
"""
import importlib.util
import io
import json
import os
import re
import shutil
import sys
import tarfile

CELL_FILE = re.compile(r"(.+)__([^.]+)\.(json|retry|repeat-\d+)$")
MAIN_LOGS = {
    "our-client": "logs",
    "our-server": "logs",
    "our-server-raised-streams": "logs-raised-streams",
    "our-client-migrating": "logs-migrating",
}
DEFAULT_CAP_MIB = 256
DEFAULT_MIN_FREE_MIB = 2048
MIB = 1024 * 1024


def gate():
    spec = importlib.util.spec_from_file_location(
        "quic_interop_gate", os.path.join(os.path.dirname(os.path.abspath(__file__)), "quic-interop-gate.py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def keeps(kind, result):
    """Whether a test with this expectation kind and runner result is one whose logs are kept."""
    if result not in ("succeeded", "unsupported"):
        return True
    return {"pass": result != "succeeded", "unsupported": result != "unsupported", "known-failure": True, "flaky": False}.get(kind, True)


def logs_dir_for(direction, suffix):
    """The runner's logs directory for one attempt of a direction (a lane prefix names the unprefixed direction's), or none."""
    bare = re.search(r"our-(?:client-migrating|client|server-raised-streams|server)$", direction)
    if bare is None:
        return None
    base = MAIN_LOGS[bare.group(0)]
    if suffix == "retry":
        return base + "-retry"
    if suffix.startswith("repeat-"):
        return "logs-" + suffix
    return base


def weight(path):
    name = os.path.basename(path).lower()
    size = os.path.getsize(path)
    if name == "output.txt":
        rank = 0
    elif "pcap" in name:
        rank = 4
    elif name.endswith((".sqlog", ".qlog", ".qlog.gz", ".sqlog.gz")):
        rank = 2
    elif "key" in name or name.endswith(".keys"):
        rank = 3
    else:
        rank = 1
    return (rank, size, path)


class Limited:
    def __init__(self, f, n):
        self.f, self.n = f, n

    def read(self, k=-1):
        k = self.n if k is None or k < 0 else min(k, self.n)
        data = self.f.read(k)
        self.n -= len(data)
        return data


def pack(out_path, sources, cap_bytes):
    """Writes the gzip tar; returns the list of cut or left-out files as (name, kept bytes, full bytes)."""
    files = []
    for label, root in sources:
        for dirpath, _, names in os.walk(root):
            for name in names:
                p = os.path.join(dirpath, name)
                if os.path.isfile(p) and not os.path.islink(p):
                    files.append((label + "/" + os.path.relpath(p, root), p))
    files.sort(key=lambda f: weight(f[1]))
    cut = []
    room = cap_bytes
    with tarfile.open(out_path, "w:gz") as tar:
        for arc, p in files:
            size = os.path.getsize(p)
            take = min(size, room)
            if take < size:
                cut.append((arc, take, size))
            if take <= 0:
                continue
            info = tarfile.TarInfo(arc)
            info.size = take
            info.mtime = os.path.getmtime(p)
            with open(p, "rb") as f:
                tar.addfile(info, Limited(f, take))
            room -= take
        if cut:
            note = "".join(f"{n}: kept {k} of {s} bytes\n" for n, k, s in cut).encode()
            info = tarfile.TarInfo("CUT.txt")
            info.size = len(note)
            tar.addfile(info, io.BytesIO(note))
    return cut


def sweep(exp_path, results, logs_root, out, direction_prefix, only_peer, cap_mib, min_free_mib):
    g = gate()
    with open(exp_path) as f:
        exp = json.load(f)
    kept = 0
    for name in sorted(os.listdir(results)):
        m = CELL_FILE.fullmatch(name)
        if not m or name.endswith(".evidence.json"):
            continue
        direction, peer, suffix = m.groups()
        if direction_prefix and not direction.startswith(direction_prefix):
            continue
        if only_peer and peer != only_peer:
            continue
        attempt_dir = logs_dir_for(direction, suffix)
        if attempt_dir is None:
            continue
        try:
            with open(os.path.join(results, name)) as f:
                run = json.load(f)
        except (OSError, ValueError):
            continue
        names = {abbr: t["name"] for abbr, t in run.get("tests", {}).items()}
        for entry in (run.get("results") or [[]])[0]:
            test = names.get(entry.get("abbr"), entry.get("abbr"))
            kind = g.expectation(exp, direction, peer, test)[0]
            if not keeps(kind, entry.get("result")):
                continue
            pair = f"ditchoom_{peer}" if "our-server" in direction else f"{peer}_ditchoom"
            where = os.path.join(logs_root, attempt_dir, pair, test)
            if not os.path.isdir(where):
                print(f"KEEP-LOGS: {direction} {peer} {test} is {entry.get('result')} (expected {kind}) and the runner left no logs in {where}", file=sys.stderr)
                continue
            cell_out = os.path.join(out, f"{direction}__{peer}")
            os.makedirs(cell_out, exist_ok=True)
            free = shutil.disk_usage(cell_out).free // MIB
            if free < min_free_mib:
                print(f"KEEP-LOGS SKIPPED: {direction} {peer} {test} is {entry.get('result')} (expected {kind}); only {free} MiB free, need {min_free_mib}", file=sys.stderr)
                continue
            sources = [(attempt_dir, where)]
            if suffix == "json":
                retry = os.path.join(logs_root, attempt_dir + "-retry", pair, test)
                if os.path.isdir(retry):
                    sources.append((attempt_dir + "-retry", retry))
            target = os.path.join(cell_out, f"{test}.{suffix}.tar.gz" if suffix != "json" else f"{test}.tar.gz")
            cut = pack(target, sources, cap_mib * MIB)
            kept += 1
            print(f"KEEP-LOGS: {direction} {peer} {test} is {entry.get('result')} (expected {kind}): kept {target} ({os.path.getsize(target)} bytes)")
            for arc, k, s in cut:
                print(f"KEEP-LOGS CUT: {direction} {peer} {test}: {arc} kept {k} of {s} bytes (cap {cap_mib} MiB)", file=sys.stderr)
    return kept


def main(argv):
    flags = {a.split("=", 1)[0]: a.split("=", 1)[1] for a in argv[1:] if a.startswith("--") and "=" in a}
    pos = [a for a in argv[1:] if not a.startswith("--")]
    if len(pos) != 4:
        print(__doc__, file=sys.stderr)
        return 2
    sweep(pos[0], pos[1], pos[2], pos[3], flags.get("--direction"), flags.get("--peer"),
          int(flags.get("--cap-mib", DEFAULT_CAP_MIB)), int(flags.get("--min-free-mib", DEFAULT_MIN_FREE_MIB)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

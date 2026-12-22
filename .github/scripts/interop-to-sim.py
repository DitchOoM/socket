#!/usr/bin/env python3
"""interop-to-sim: a QUIC interop cell's network, as a schedule file a local test replays.

  interop-to-sim.py <run-id> <direction>/<peer>/<test>      download the cell's artifacts (gh) and convert
  interop-to-sim.py <cell dir> [--results <dir>]            convert a downloaded cell:  <dir>/sim/trace_node_{left,right}.pcap
  options: --out FILE (the schedule text, default build/interop-to-sim/<name>.isched; the converter's input, never committed)
           --repo OWNER/NAME  --cache DIR  --name NAME
           --text-only  stop at the schedule text: write no recording (what the tests of this script use; no Gradle is run)
           --install    also keep the recording as a test resource of :quic-quiche and write the cell's test beside the other
                        condition replays (both are committed; the test is named Interop<Name>Tests)

What it reads: the interop runner's network simulator keeps one capture on each side of the lossy link (sim/trace_node_left.pcap
at the client, trace_node_right.pcap at the server). The simulator writes no log of its own decisions, so the fates are read
from the two captures: a datagram seen leaving one side and not arriving on the other was dropped; one that arrives with some
bytes changed was corrupted; the rest were delivered, with the delay the two clocks show. Nothing is guessed from our logs.

What it writes: one `socket-recording v5` SYNTHETIC file (<name>.rec next to the schedule text): the repository's one recording format,
with the datagram fates as `udp` events. The capture reader writes the schedule text of docs/docs/quic/interop-to-sim.md (version 1, one
line per datagram) as the converter's input, and the Kotlin converter (InteropScheduleToV5Test, run by Gradle) writes the recording: only
`recordConformance` writes the SYNTHETIC label, so this script never writes a recording itself.
Stdlib only. Downloaded artifacts are data: nothing in them is executed.
"""
import argparse
import os
import re
import struct
import subprocess
import sys
from pathlib import Path

FORMAT = "interop-sim-schedule"
VERSION = 1
ROOT = Path(__file__).resolve().parents[2]
DEFAULT_REPO = "DitchOoM/socket"

# a corrupted datagram differs from the sent one in few bytes; a different datagram of the same size differs in nearly all
CORRUPT_MAX_SHARE = 8  # at most 1/8 of the bytes differ
MATCH_LOOKAHEAD = 64  # how many unmatched receiver datagrams an exact match is looked for in
CORRUPT_WITHIN_US = 1_000_000  # a corrupted datagram arrives within this long of being sent
CLOCK_SLACK_US = 1_000  # the two captures share the simulator's clock; this much disagreement is tolerated


class Refusal(Exception):
    pass


# ---------------------------------------------------------------- capture files

def read_capture(path):
    """[(time_us, frame bytes)] of a pcapng or classic pcap file."""
    d = Path(path).read_bytes()
    if len(d) < 24:
        raise Refusal(f"{path}: not a capture (too short)")
    magic = d[:4]
    if magic == b"\x0a\x0d\x0d\x0a":
        return _pcapng(d, path)
    if magic in (b"\xd4\xc3\xb2\xa1", b"\xa1\xb2\xc3\xd4", b"\x4d\x3c\xb2\xa1", b"\xa1\xb2\x3c\x4d"):
        return _pcap(d, magic)
    raise Refusal(f"{path}: not a pcap or pcapng file")


def _pcapng(d, path):
    out, o, resolution = [], 0, {}
    iface = 0
    while o + 12 <= len(d):
        btype, blen = struct.unpack_from("<II", d, o)
        if blen < 12 or o + blen > len(d):
            break
        if btype == 1:  # interface description: default resolution is microseconds; option 9 is if_tsresol
            resolution[iface] = 1e-6
            p = o + 16
            while p + 4 <= o + blen - 4:
                code, ln = struct.unpack_from("<HH", d, p)
                if code == 0:
                    break
                if code == 9 and ln >= 1:
                    v = d[p + 4]
                    resolution[iface] = (2.0 ** -(v & 0x7F)) if v & 0x80 else 10.0 ** -v
                p += 4 + ((ln + 3) & ~3)
            iface += 1
        elif btype == 6:
            i, hi, lo, cap, _orig = struct.unpack_from("<IIIII", d, o + 8)
            t_us = round(((hi << 32) | lo) * resolution.get(i, 1e-6) * 1e6)
            out.append((t_us, d[o + 28:o + 28 + cap]))
        o += blen  # block lengths are already padded to 4 bytes
    return out


def _pcap(d, magic):
    little = magic in (b"\xd4\xc3\xb2\xa1", b"\x4d\x3c\xb2\xa1")
    nano = magic in (b"\x4d\x3c\xb2\xa1", b"\xa1\xb2\x3c\x4d")
    e = "<" if little else ">"
    out, o = [], 24
    while o + 16 <= len(d):
        sec, frac, cap, _orig = struct.unpack_from(e + "IIII", d, o)
        out.append((sec * 1_000_000 + (frac // 1000 if nano else frac), d[o + 16:o + 16 + cap]))
        o += 16 + cap
    return out


class Dgram:
    __slots__ = ("t", "src", "sport", "dst", "dport", "payload", "n")

    def __init__(self, t, src, sport, dst, dport, payload):
        self.t, self.src, self.sport, self.dst, self.dport, self.payload = t, src, sport, dst, dport, payload


def udp_datagrams(frames):
    """The UDP datagrams (IPv4 and IPv6, Ethernet framed) of a capture, in capture order."""
    out = []
    for t, f in frames:
        if len(f) < 14:
            continue
        et = f[12:14]
        if et == b"\x08\x00" and len(f) >= 34 and f[23] == 17:
            ihl = (f[14] & 15) * 4
            u = 14 + ihl
            if len(f) < u + 8:
                continue
            sport, dport, ulen = struct.unpack_from(">HHH", f, u)
            body = f[u + 8:u + ulen]
            out.append(Dgram(t, f[26:30].hex(), sport, f[30:34].hex(), dport, body))
        elif et == b"\x86\xdd" and len(f) >= 62 and f[20] == 17:
            sport, dport, ulen = struct.unpack_from(">HHH", f, 54)
            out.append(Dgram(t, f[22:38].hex(), sport, f[38:54].hex(), dport, f[62:54 + ulen]))
    return out


# ---------------------------------------------------------------- QUIC packet shapes (RFC 9000 section 17, headers are not protected)

def _varint(b, o):
    n = 1 << (b[o] >> 6)
    v = b[o] & 0x3F
    for i in range(1, n):
        v = (v << 8) | b[o + i]
    return v, o + n


def shape_of(p):
    """The coalesced packets' kinds: I Initial, Z 0-RTT, H Handshake, R Retry, V version negotiation, 1 short header, ? unreadable."""
    kinds, o = [], 0
    try:
        while o < len(p):
            b0 = p[o]
            if b0 == 0 and not any(p[o:]):
                break  # zero padding after the last packet
            if not b0 & 0x80:
                kinds.append("1")
                break
            ver = struct.unpack_from(">I", p, o + 1)[0]
            q = o + 5
            dl = p[q]
            q += 1 + dl
            sl = p[q]
            q += 1 + sl
            if ver == 0:
                kinds.append("V")
                break
            t = (b0 >> 4) & 3
            if t == 3:
                kinds.append("R")
                break
            if t == 0:
                tl, q = _varint(p, q)
                q += tl
            ln, q = _varint(p, q)
            kinds.append("IZH"[0 if t == 0 else 1 if t == 1 else 2])
            o = q + ln
    except (IndexError, struct.error):
        kinds.append("?")
    return ",".join(kinds) or "?"


# ---------------------------------------------------------------- fates

def match_direction(sent, received):
    """Pair each datagram of `sent` (seen leaving) with the datagram of `received` (seen arriving) it became.

    Two passes, both in sending order: first a datagram that arrives byte for byte as sent (the first such unmatched arrival
    in the lookahead), then, for each datagram left over, the unmatched arrival of the same size that differs in the fewest
    bytes (at most 1/8 of them) and arrived no earlier than it was sent and within CORRUPT_WITHIN_US of it. The time bound
    matters: datagrams that end in a long run of zero padding differ from each other in few bytes.
    Returns [(sent, None | (received, changed_bytes, first_changed))] and the arrivals nothing was sent for."""
    pool = list(received)
    result = [None] * len(sent)
    for si, s in enumerate(sent):
        for i, r in enumerate(pool[:MATCH_LOOKAHEAD]):
            if r.payload == s.payload and r.t >= s.t - CLOCK_SLACK_US:
                result[si] = (pool.pop(i), 0, -1)
                break
    for si, s in enumerate(sent):
        if result[si] is not None:
            continue
        best = None
        for i, r in enumerate(pool):
            if len(r.payload) != len(s.payload) or not (-CLOCK_SLACK_US <= r.t - s.t <= CORRUPT_WITHIN_US):
                continue
            diff = [k for k, (a, b) in enumerate(zip(s.payload, r.payload)) if a != b]
            if diff and len(diff) * CORRUPT_MAX_SHARE <= len(s.payload) and (best is None or len(diff) < best[1]):
                best = (i, len(diff), diff[0])
        if best is not None:
            i, n, first = best
            result[si] = (pool.pop(i), n, first)
    return [(s, result[i]) for i, s in enumerate(sent)], pool


def flow_key(d):
    return tuple(sorted([(d.src, d.sport), (d.dst, d.dport)]))


def build(left, right):
    """Connections of the cell: [{'client': (addr, port), 'server': ..., 'rows': [...], 'extra': n}], in order of first datagram."""
    flows = {}
    for side, ds in (("L", left), ("R", right)):
        for d in ds:
            if d.payload:
                flows.setdefault(flow_key(d), {"L": [], "R": []})[side].append(d)
    conns = []
    for key, sides in flows.items():
        both = sorted(sides["L"] + sides["R"], key=lambda d: d.t)
        if not both:
            continue
        # the client is whoever sent the first datagram seen on its own side with a long header; the server listens on 443-ish
        first = min(sides["L"] + sides["R"], key=lambda d: d.t)
        client = (first.src, first.sport)
        server = (first.dst, first.dport)
        c2s_l = [d for d in sides["L"] if (d.src, d.sport) == client]
        s2c_l = [d for d in sides["L"] if (d.src, d.sport) == server]
        c2s_r = [d for d in sides["R"] if (d.src, d.sport) == client]
        s2c_r = [d for d in sides["R"] if (d.src, d.sport) == server]
        rows, extra = [], 0
        for direction, sent, got in (("c2s", c2s_l, c2s_r), ("s2c", s2c_r, s2c_l)):
            paired, stray = match_direction(sent, got)
            extra += len(stray)
            for s, hit in paired:
                rows.append((s.t, direction, s, hit))
        rows.sort(key=lambda r: r[0])
        conns.append({"client": client, "server": server, "rows": rows, "extra": extra, "t0": rows[0][0] if rows else 0})
    conns.sort(key=lambda c: c["t0"])
    return conns


def render(conns, cell, source, role):
    """The schedule text. Addresses and ports are replaced by the connection's ordinal."""
    lines = [
        f"{FORMAT} {VERSION}",
        "# Written by interop-to-sim. Plain text, one line per datagram; see docs/docs/quic/interop-to-sim.md.",
        f"cell {cell}",
        f"source {source}",
        f"ours {role}",
        f"connections {len(conns)}",
    ]
    for n, c in enumerate(conns, 1):
        t0 = c["t0"]
        rows = c["rows"]
        counts = {"delivered": 0, "dropped": 0, "corrupted": 0}
        body = []
        idx = {"c2s": 0, "s2c": 0}
        for t, direction, s, hit in rows:
            idx[direction] += 1
            sh = shape_of(s.payload)
            head = f"d {direction} {idx[direction]} t={t - t0} size={len(s.payload)} shape={sh}"
            if hit is None:
                counts["dropped"] += 1
                body.append(f"{head} dropped")
            else:
                r, changed, first = hit
                at = r.t - t0
                if changed:
                    counts["corrupted"] += 1
                    body.append(f"{head} corrupted at={at} first={first} bytes={changed}")
                else:
                    counts["delivered"] += 1
                    body.append(f"{head} delivered at={at}")
        lines.append(f"connection {n} datagrams={len(rows)} delivered={counts['delivered']} dropped={counts['dropped']} "
                     f"corrupted={counts['corrupted']} unmatched-arrivals={c['extra']}")
        lines += body
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------- cells and artifacts

def cell_dir_in(root, test):
    """The directory holding sim/ for `test` below an extracted interop-logs artifact."""
    for p in sorted(Path(root).rglob("trace_node_left.pcap")):
        if p.parent.parent.name == test:
            return p.parent.parent
    return None


def result_of(results_dir, direction, peer, test):
    """What the runner says the cell did: succeeded / failed / unsupported, from <direction>__<peer>.json."""
    if not results_dir:
        return "unknown"
    f = Path(results_dir) / f"{direction}__{peer}.json"
    if not f.is_file():
        return "unknown"
    import json
    try:
        data = json.loads(f.read_text())
    except ValueError:
        return "unknown"
    for row in data.get("results", []):
        for r in row:
            if r.get("name") == test:
                return r.get("result", "unknown")
    return "unknown"


def shard_of(test):
    try:
        import json
        shards = json.loads((ROOT / "test-harness" / "quic-interop" / "shards.json").read_text())
    except (OSError, ValueError):
        return "rest"
    for name, tests in shards.items():
        if isinstance(tests, list) and test in tests:
            return name
    return "rest"


def download(repo, run, name, dest):
    d = Path(dest) / name
    if d.is_dir() and any(d.iterdir()):
        return d
    d.mkdir(parents=True, exist_ok=True)
    p = subprocess.run(["gh", "run", "download", run, "--repo", repo, "-n", name, "-D", str(d)],
                       stdin=subprocess.DEVNULL, capture_output=True, text=True)
    if p.returncode != 0:
        raise Refusal(f"could not download artifact {name}: {p.stderr.strip()[:200]}")
    return d


def convert_dir(cell_dir, cell, source, role, out):
    left = Path(cell_dir) / "sim" / "trace_node_left.pcap"
    right = Path(cell_dir) / "sim" / "trace_node_right.pcap"
    for f in (left, right):
        if not f.is_file():
            raise Refusal(f"{f} is missing: this cell kept no capture of the simulated link")
    conns = build(udp_datagrams(read_capture(left)), udp_datagrams(read_capture(right)))
    if not conns:
        raise Refusal("the captures hold no UDP datagram")
    text = render(conns, cell, source, role)
    Path(out).parent.mkdir(parents=True, exist_ok=True)
    Path(out).write_text(text)
    return conns


REBIND_TESTS = ("rebind-port", "rebind-addr", "connectionmigration", "ipv6")
MODULE = ROOT / "quic-quiche" / "src" / "jvmTest"
TEST_DIR = MODULE / "kotlin" / "com" / "ditchoom" / "quic" / "quiche" / "replay" / "conditions"
RESOURCE_DIR = MODULE / "resources" / "interop-sim"

TEST_TEMPLATE = """// GENERATED by scripts/interop-to-sim: regenerate, do not edit.
// Cell: {cell}; the interop runner said {verdict} ({source}).
// Replays the cell's network fates between our client and our server on a virtual clock with quiche's draws pinned
// (docs/docs/quic/interop-to-sim.md): it reproduces the network, not the cell's peer.
package com.ditchoom.quic.quiche.replay.conditions

import kotlin.test.Test

class {cls} {{
    /** {criterion} */
    @Test
    fun everyConnectionOfTheCellCompletesItsRequest() {{
        InteropCellReplay.everyConnectionDownloads(InteropCellReplay.resource("{name}"))
    }}
}}
"""


def to_v5(text_path, rec_path):
    """The recording of the schedule text, written by the Kotlin converter (the one writer of the SYNTHETIC label)."""
    head = subprocess.run(["git", "-C", str(ROOT), "rev-parse", "HEAD"], capture_output=True, text=True)
    if head.returncode != 0:
        raise Refusal("the recording names the commit it is made at, and git could not say which")
    Path(rec_path).parent.mkdir(parents=True, exist_ok=True)
    Path(rec_path).unlink(missing_ok=True)
    env = dict(os.environ, INTEROP_SCHEDULE_IN=str(Path(text_path).resolve()), INTEROP_SCHEDULE_OUT=str(Path(rec_path).resolve()),
               INTEROP_COMMIT=head.stdout.strip())
    cmd = [str(ROOT / "gradlew"), ":quic-quiche:jvmSimTest", "--no-build-cache", "--no-watch-fs", "--tests",
           "com.ditchoom.quic.quiche.replay.conditions.InteropScheduleToV5Test"]
    done = subprocess.run(cmd, cwd=str(ROOT), env=env)
    if done.returncode != 0 or not Path(rec_path).is_file():
        raise Refusal(f"the converter wrote no recording ({' '.join(cmd)})")


def camel(name):
    return "".join(w[:1].upper() + w[1:] for w in re.split(r"[^A-Za-z0-9]+", name) if w)


def install(name, recording_path, cell, source, verdict):
    RESOURCE_DIR.mkdir(parents=True, exist_ok=True)
    TEST_DIR.mkdir(parents=True, exist_ok=True)
    (RESOURCE_DIR / f"{name}.rec").write_bytes(Path(recording_path).read_bytes())
    cls = f"Interop{camel(name)}Tests"
    test = TEST_DIR / f"{cls}.kt"
    test.write_text(TEST_TEMPLATE.format(
        cell=cell, verdict=verdict, source=source, cls=cls, name=name,
        criterion="Every connection of the cell completes its request: the interop runner's criterion for its transfer tests."))
    return test


def main(argv):
    ap = argparse.ArgumentParser(prog="interop-to-sim", description=__doc__.split("\n")[0])
    ap.add_argument("target", help="a run id (with CELL) or a downloaded cell directory")
    ap.add_argument("cell", nargs="?", help="<direction>/<peer>/<test>, e.g. our-server/quiche/handshakeloss")
    ap.add_argument("--results", help="a downloaded interop-results directory (the cell's verdict goes in the header)")
    ap.add_argument("--repo", default=DEFAULT_REPO)
    ap.add_argument("--cache", default=os.environ.get("INTEROP_TO_SIM_CACHE", str(ROOT / "build" / "interop-to-sim")))
    ap.add_argument("--out")
    ap.add_argument("--name")
    ap.add_argument("--source", help="what the schedule header says it came from (default: the run, or 'local cell directory')")
    ap.add_argument("--install", action="store_true")
    ap.add_argument("--text-only", action="store_true")
    a = ap.parse_args(argv)
    try:
        if a.target.isdigit():
            if not a.cell or a.cell.count("/") != 2:
                ap.error("a run id needs a cell: <direction>/<peer>/<test>")
            direction, peer, test = a.cell.split("/")
            if direction not in ("our-client", "our-server"):
                ap.error("direction is our-client or our-server")
            shard = shard_of(test)
            base = Path(a.cache) / a.target / "artifacts"
            logs = download(a.repo, a.target, f"interop-logs-{direction}-{peer}-{shard}", base)
            try:
                results = download(a.repo, a.target, f"interop-results-{direction}-{peer}-{shard}", base)
            except Refusal:
                results = None
            cell_dir = cell_dir_in(logs, test)
            if cell_dir is None:
                raise Refusal(f"artifact interop-logs-{direction}-{peer}-{shard} holds no sim captures for {test}")
            source = f"run {a.target}, artifact interop-logs-{direction}-{peer}-{shard}"
        else:
            cell_dir = Path(a.target)
            if not cell_dir.is_dir():
                raise Refusal(f"{cell_dir} is not a directory")
            if not a.cell or a.cell.count("/") != 2:
                ap.error("a cell directory needs the cell name: <direction>/<peer>/<test>")
            direction, peer, test = a.cell.split("/")
            results = a.results
            source = a.source or "local cell directory"
        role = "server" if direction == "our-server" else "client"
        verdict = result_of(results, direction, peer, test)
        name = a.name or f"{direction}-{peer}-{test}"
        out = a.out or str(Path(a.cache) / f"{name}.isched")
        if test in REBIND_TESTS:
            raise Refusal(f"{test}: a rebind spreads one connection over several flows, and the replay link has one; "
                          "use ConditionReplay's rebinds (docs/docs/quic/interop-to-sim.md, limits)")
        conns = convert_dir(cell_dir, f"{direction}/{peer}/{test} runner-result={verdict}", source, role, out)
        rec = str(Path(out).with_suffix(".rec"))
        if not a.text_only:
            to_v5(out, rec)
    except Refusal as e:
        print(f"interop-to-sim: {e}", file=sys.stderr)
        return 2
    d = sum(1 for c in conns for r in c["rows"] if r[3] is None)
    k = sum(1 for c in conns for r in c["rows"] if r[3] is not None and r[3][1])
    total = sum(len(c["rows"]) for c in conns)
    print(f"wrote {out}" + ("" if a.text_only else f" and {rec}"))
    if a.install:
        if a.text_only:
            print("interop-to-sim: --install needs the recording: leave out --text-only", file=sys.stderr)
            return 2
        t = install(name, rec, f"{direction}/{peer}/{test}", source, verdict)
        print(f"installed {RESOURCE_DIR / (name + '.rec')} and {t}")
    print(f"  {len(conns)} connection(s), {total} datagram(s): {d} dropped, {k} corrupted; runner result: {verdict}")
    if not a.text_only:
        print(f"  replay: INTEROP_SCHEDULE={rec} ./gradlew :quic-quiche:jvmSimTest --tests '*InteropScheduleFileTests*'")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

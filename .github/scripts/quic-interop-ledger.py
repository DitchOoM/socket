#!/usr/bin/env python3
"""The packet ledger of one interop test: every datagram each side sent on a connection, what the simulated link did
with it, and which QUIC frames it carried. Nothing in it is inferred from probability: the simulator's two captures
(trace_node_left.pcap on the client's side of the link, trace_node_right.pcap on the server's) hold each datagram as
its sender put it on the link and as the link delivered it, and tshark reads the frames with the endpoints' TLS keys.

Usage (library): build(test_dir, side) -> {"origin_ms": capture ms of time 0, "connections": {connection: {"port": the client's UDP port, "cids": [connection ids seen in
its packet headers, hex], "datagrams": [datagram, ...]}}} or a Missing(reason). A connection is what the dissector tracks
as one (it follows the ids each side issues), so two connections of a peer that reuses one UDP port stay apart.
A datagram that arrived (delivered or corrupted) also carries "arrived", the far capture's time of it.

A datagram is {"t": ms since the capture's first datagram, "from": "us" | "peer", "fate": "delivered" | "lost" |
"corrupted", "bytes": n, "packets": [packet, ...]} and a packet is {"space": "initial" | "0RTT" | "handshake" |
"1RTT", "pn": n, "frames": [frame, ...]} with frames
  ["crypto", offset, length]  ["stream", id, offset, length, fin]  ["ack", [[low, high], ...]]
  ["handshake_done"]  ["close", code]  ["ping"]  ["other", type]  (padding is left out).
A long-header packet also carries "dcid" and "scid" (hex), the ids its header names.
A packet tshark could not decrypt carries "frames": null, which a judge must treat as unknown, never as empty.

Fate is read from the two captures by content: the sender's capture holds every datagram it sent; one the other
capture holds with the same bytes was delivered, one it holds with the same addresses and length but other bytes was
corrupted, any other was lost: dropped by the link, or damaged (the corrupt-rate scenario's datagrams never appear in
the receiver's capture, and the simulator's log calls them "Corrupting"). Either way it did not arrive intact.
"""
import collections
import importlib.util
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
from dataclasses import dataclass

HERE = os.path.dirname(os.path.abspath(__file__))
FETCH_SECONDS = 600
SPACES = {0: "initial", 1: "0RTT", 2: "handshake"}


@dataclass(frozen=True)
class Missing:
    """The ledger cannot be built; [reason] says what was absent. A judge treats it as no evidence."""

    reason: str


def load_evidence_module():
    spec = importlib.util.spec_from_file_location("quic_interop_evidence", os.path.join(HERE, "quic-interop-evidence.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def keep_duplicates(pairs):
    """tshark writes a coalesced datagram's packets as one JSON object with the key "quic" repeated; a plain loads keeps
    only the last. A repeated key becomes a list of its values."""
    out = {}
    for key, value in pairs:
        if key in out:
            if not isinstance(out[key], _Repeated):
                out[key] = _Repeated([out[key]])
            out[key].append(value)
        else:
            out[key] = value
    return out


class _Repeated(list):
    pass


def as_list(value):
    if value is None:
        return []
    return value if isinstance(value, list) else [value]


def first_int(value, default=0):
    value = as_list(value)
    if not value:
        return default
    try:
        return int(str(value[0]), 0)
    except ValueError:
        return default


def find_all(node, key):
    """Every value of [key] anywhere in a decoded frame (tshark nests repeated ACK ranges in a tree)."""
    out = []
    if isinstance(node, dict):
        for k, v in node.items():
            if k == key:
                out += v if isinstance(v, _Repeated) else [v]
            else:
                out += find_all(v, key)
    elif isinstance(node, list):
        for v in node:
            out += find_all(v, key)
    return out


def ack_ranges(frame):
    """[[low, high]] a decoded ACK frame acknowledges (RFC 9000 §19.3.1)."""
    high = first_int(frame.get("quic.ack.largest_acknowledged"))
    low = high - first_int(frame.get("quic.ack.first_ack_range"))
    ranges = [[low, high]]
    gaps = [int(g, 0) for g in find_all(frame, "quic.ack.gap") if isinstance(g, str)]
    lengths = [int(g, 0) for g in find_all(frame, "quic.ack.ack_range") if isinstance(g, str)]
    for gap, length in zip(gaps, lengths):
        high = low - gap - 2
        low = high - length
        ranges.append([low, high])
    return ranges


def frame_of(frame):
    kind = first_int(frame.get("quic.frame_type"), -1)
    if kind == 0:
        return None
    if kind == 1:
        return ["ping"]
    if kind in (2, 3):
        return ["ack", ack_ranges(frame)]
    if kind == 6:
        return ["crypto", first_int(frame.get("quic.crypto.offset")), first_int(frame.get("quic.crypto.length"))]
    if 8 <= kind <= 15:
        return ["stream", first_int(frame.get("quic.stream.stream_id")), first_int(frame.get("quic.stream.offset")),
                first_int(frame.get("quic.stream.length")), bool(kind & 1)]
    if kind == 0x1E:
        return ["handshake_done"]
    if kind in (0x1C, 0x1D):
        return ["close", first_int(frame.get("quic.cc.error_code") or frame.get("quic.cc_error_code"))]
    return ["other", kind]


def packet_of(quic):
    if isinstance(quic.get("quic.short"), dict):
        quic = {**quic, **quic["quic.short"]}
    if "quic.header_form" not in quic:
        return None  # coalesced padding or a datagram this dissector took for no packet
    long_header = first_int(quic.get("quic.header_form")) == 1
    space = SPACES.get(first_int(quic.get("quic.long.packet_type")), "retry") if long_header else "1RTT"
    info = quic.get("QUIC Connection information")
    base = {
        "space": space,
        "conn": first_int(info.get("quic.connection.number"), -1) if isinstance(info, dict) else -1,
        "cids": [str(quic[k]).replace(":", "") for k in ("quic.dcid", "quic.scid") if isinstance(quic.get(k), str) and quic[k]],
    }
    if long_header:
        # The ids a long header names in the clear: who the packet is for (dcid) and who sent it (scid), which is how a verdict
        # tells one connection of a server from another that answers the same client.
        base.update({name: str(quic[k]).replace(":", "") for name, k in (("dcid", "quic.dcid"), ("scid", "quic.scid"))
                     if isinstance(quic.get(k), str) and quic[k]})
    if "quic.packet_number" not in quic:
        return {**base, "pn": None, "frames": None}
    frames = [f for f in (frame_of(x) for x in as_list(quic.get("quic.frame")) if isinstance(x, dict)) if f is not None]
    return {**base, "pn": first_int(quic.get("quic.packet_number")), "frames": frames}


def address_bytes(text):
    return bytes(int(x) for x in text.split("."))


def write_pcap(path, datagrams):
    """A nanosecond pcap of [datagrams] (read_capture tuples) as Ethernet/IPv4/UDP frames, in the order given."""
    with open(path, "wb") as f:
        f.write(struct.pack("<IHHiIII", 0xA1B23C4D, 2, 4, 0, 0, 65535, 1))
        for at, src, sport, dst, dport, payload in datagrams:
            udp = struct.pack(">HHHH", sport, dport, 8 + len(payload), 0) + payload
            ip = struct.pack(">BBHHHBBH", 0x45, 0, 20 + len(udp), 0, 0x4000, 64, 17, 0) + address_bytes(src) + address_bytes(dst)
            frame = bytes(12) + b"\x08\x00" + ip + udp
            ns = round(at * 1_000_000)
            f.write(struct.pack("<IIII", ns // 1_000_000_000, ns % 1_000_000_000, len(frame), len(frame)) + frame)


def decode(capture, keylog):
    """[[packet, ...]] per IPv4 UDP datagram of [capture], in file order, as tshark reads it with [keylog]."""
    tshark = shutil.which("tshark")
    if tshark is None:
        return Missing("tshark is not installed")
    try:
        done = subprocess.run(
            [tshark, "-n", "-r", capture, "-o", f"tls.keylog_file:{keylog}", "-d", "udp.port==443,quic",
             "-Y", "ip && udp", "-T", "json"],
            capture_output=True, text=True, timeout=FETCH_SECONDS, check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as e:
        return Missing(f"tshark failed on {os.path.basename(capture)}: {e}")
    if done.returncode != 0:
        return Missing(f"tshark exited {done.returncode} on {os.path.basename(capture)}")
    try:
        parsed = json.loads(done.stdout or "[]", object_pairs_hook=keep_duplicates)
    except json.JSONDecodeError:
        return Missing(f"tshark's output for {os.path.basename(capture)} is not JSON")
    out = []
    for p in parsed:
        quic = p["_source"]["layers"].get("quic")
        out.append([p for p in (packet_of(q) for q in as_list(quic) if isinstance(q, dict)) if p is not None])
    return out


def fates(sent, received):
    """[(fate, arrival ms or None)] for each datagram of [sent] (read_capture tuples, in order) given the far capture's
    [received]."""
    held = collections.defaultdict(list)
    for d in received:
        held[(d[2], d[4], d[5])].append(d[0])
    out = []
    for d in sent:
        arrivals = held.get((d[2], d[4], d[5]))
        if arrivals:
            out.append(["delivered", arrivals.pop(0)])
        else:
            out.append([None, None])
    # What is left on the far side arrived changed: pair each with the earliest unmatched send of the same size.
    shapes = collections.defaultdict(list)
    for (sport, dport, payload), arrivals in held.items():
        shapes[(sport, dport, len(payload))] += arrivals
    for queue in shapes.values():
        queue.sort()
    for i, d in enumerate(sent):
        if out[i][0] is None:
            queue = shapes.get((d[2], d[4], len(d[5])))
            if queue and queue[0] >= d[0]:
                out[i] = ["corrupted", queue.pop(0)]
            else:
                out[i] = ["lost", None]
    return out


def build(test_dir, side, ev=None):
    """{client UDP port: [datagram]} in time order for every connection of the test, or Missing."""
    ev = ev or load_evidence_module()
    peer_side = "server" if side == "client" else "client"
    paths = {s: os.path.join(test_dir, "sim", ev.CAPTURE[s]) for s in ev.CAPTURE}
    if not all(os.path.exists(p) for p in paths.values()):
        return Missing("a simulator capture is absent")
    keys = [os.path.join(test_dir, r, "keys.log") for r in ("client", "server")]
    keys = [k for k in keys if os.path.exists(k) and os.path.getsize(k) > 0]
    if not keys:
        return Missing("no TLS key log")
    captures = {s: ev.read_capture(p) for s, p in paths.items()}
    if not captures["client"] or not captures["server"]:
        return Missing("a simulator capture holds no datagram")
    # Both captures are read as one, in time order: a datagram the link dropped is in the sender's capture only, and
    # the dissector needs the ServerHello (its cipher) to read the packets that follow it on either side.
    merged = sorted(((d, s, i) for s in captures for i, d in enumerate(captures[s])), key=lambda x: x[0][0])
    with tempfile.TemporaryDirectory() as scratch:
        keylog, pcap = os.path.join(scratch, "keys"), os.path.join(scratch, "all.pcap")
        with open(keylog, "w") as joined:
            for k in keys:
                with open(k, errors="replace") as f:
                    joined.write(f.read() + "\n")
        write_pcap(pcap, [d for d, _, _ in merged])
        decoded_all = decode(pcap, keylog)
    if isinstance(decoded_all, Missing):
        return decoded_all
    if len(decoded_all) != len(merged):
        return Missing(f"tshark read {len(decoded_all)} datagrams of {len(merged)}")
    decoded = {s: [None] * len(captures[s]) for s in captures}
    for (d, s, i), packets in zip(merged, decoded_all):
        decoded[s][i] = packets
    origin = min(d[0] for s in captures for d in captures[s])
    groups = {}
    for sender in ("client", "server"):
        other = "server" if sender == "client" else "client"
        address = ev.OUR_ADDRESS[sender]
        mine = [(i, d) for i, d in enumerate(captures[sender]) if d[1] == address]
        fate = fates([d for _, d in mine], [d for d in captures[other] if d[1] == address])
        for (i, d), (f, arrived) in zip(mine, fate):
            packets = decoded[sender][i]
            number = next((p["conn"] for p in packets if p["conn"] >= 0), -1)
            group = groups.setdefault(number, {"port": d[2] if sender == "client" else d[4], "cids": set(), "datagrams": []})
            group["cids"].update(cid for p in packets for cid in p["cids"])
            group["datagrams"].append({
                "t": round(d[0] - origin, 3),
                "from": "us" if sender == side else "peer",
                "fate": f,
                "arrived": None if arrived is None else round(arrived - origin, 3),
                "bytes": len(d[5]),
                "packets": [{k: v for k, v in p.items() if k not in ("conn", "cids")} for p in packets],
            })
    for group in groups.values():
        group["cids"] = sorted(group["cids"])
        group["datagrams"].sort(key=lambda x: x["t"])
    return {"origin_ms": origin, "connections": {str(n): g for n, g in groups.items()}}


def main(argv):
    if len(argv) != 3:
        print(__doc__, file=sys.stderr)
        return 2
    result = build(argv[1], argv[2])
    if isinstance(result, Missing):
        print(f"no ledger: {result.reason}")
        return 1
    json.dump(result, sys.stdout)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

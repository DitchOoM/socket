#!/usr/bin/env python3
"""Pair a walk's server qlog records with the device records of the same connections.

    ./qlog-pair.py <server-qlog-dir> <device-qlog-dir> [<device-qlog-dir> …]

A device names each connection's qlog by lane (`conn-v6-0007.sqlog`, then `conn-v6-0007_seg0002.sqlog`
and on); the server names its record by its own session id (`quiche-server-<id>.sqlog`, then
`…_seg0002.sqlog`). Neither name says which is which, but both heads open with the connection's first
Initial: the client's first `packet_sent` and the server's first `packet_received` carry the same two
connection ids, the client's own source CID (`scid`) and the original destination CID it picked
(`dcid`). The client's scid is the pairing key. The server's `parameters_set` does not state the
original destination CID in a head segment (only in a later one, if at all), which is why an earlier
version of this script paired nothing against a current server; a record whose first Initial has
rotated out of its head falls back to the `parameters_set` ids when they are there.

Prints one row per device connection — its server record, or why it has none — then the server records
no device claimed (another client, a health check), and writes the same rows to PAIRS.tsv in the server
directory.
"""
import os
import re
import sys

ODCID = re.compile(rb'"initiator":"(local|remote)"[^}]*?"original_destination_connection_id":"([0-9a-f]+)"')
# The first Initial of the connection, as the client sent it and the server received it: both ids are in its header.
FIRST_INITIAL = {
    "sent": re.compile(rb'"name":"quic:packet_sent","data":\{"header":\{"packet_type":"initial"[^}]*?"scid":"([0-9a-f]+)","dcid":"([0-9a-f]+)"'),
    "received": re.compile(rb'"name":"quic:packet_received","data":\{"header":\{"packet_type":"initial"[^}]*?"scid":"([0-9a-f]+)","dcid":"([0-9a-f]+)"'),
}
HEAD_BYTES = 256 * 1024


def heads(directory):
    """{record name: path of its head segment} — every `<name>.sqlog` that is not a `_segNNNN` continuation."""
    found = {}
    for name in sorted(os.listdir(directory)):
        if name.endswith(".sqlog") and not re.search(r"_seg\d+\.sqlog$", name):
            found[name[: -len(".sqlog")]] = os.path.join(directory, name)
    return found


def head_bytes(path):
    with open(path, "rb") as f:
        return f.read(HEAD_BYTES)


def odcid(path, initiator):
    """The original destination CID a head's `parameters_set` from [initiator] states, or None when it has none."""
    for m in ODCID.finditer(head_bytes(path)):
        if m.group(1).decode() == initiator:
            return m.group(2).decode()
    return None


def first_initial(path, direction):
    """(client scid, original destination CID) of the first Initial a head recorded as [direction] ("sent" / "received"), or None."""
    m = FIRST_INITIAL[direction].search(head_bytes(path))
    return (m.group(1).decode(), m.group(2).decode()) if m else None


def keys(path, direction, initiator):
    """The ids that name this record's connection: (scid, dcid) from its first Initial, the dcid alone from its parameters_set."""
    initial = first_initial(path, direction)
    if initial:
        return initial
    legacy = odcid(path, initiator)
    return (None, legacy) if legacy else (None, None)


def pair(server_dir, device_dirs):
    """(rows, unclaimed): one row per device record, and the server records no device record matched."""
    by_scid, by_odcid = {}, {}
    for name, path in heads(server_dir).items():
        scid, dcid = keys(path, "received", "local")
        if scid:
            by_scid.setdefault(scid, []).append(name)
        elif dcid:
            by_odcid.setdefault(dcid, []).append(name)
    claimed = set()
    rows = []
    for device_dir in device_dirs:
        label = os.path.basename(os.path.normpath(device_dir))
        for name, path in heads(device_dir).items():
            scid, dcid = keys(path, "sent", "remote")
            if scid is None and dcid is None:
                rows.append((f"{label}/{name}", "-", "-", "no first Initial or peer parameters: the handshake never started or completed"))
                continue
            servers = by_scid.get(scid, []) if scid else []
            if not servers and dcid:
                servers = by_odcid.get(dcid, [])
            claimed.update(servers)
            rows.append((f"{label}/{name}", ",".join(servers) or "-", dcid or scid, "" if servers else "no server record with this id"))
    unclaimed = sorted(n for names in list(by_scid.values()) + list(by_odcid.values()) for n in names if n not in claimed)
    return rows, unclaimed


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__.strip().splitlines()[2].strip())
    server_dir, device_dirs = sys.argv[1], sys.argv[2:]
    rows, unclaimed = pair(server_dir, device_dirs)
    lines = ["device\tserver\todcid\tnote"] + ["\t".join(r) for r in rows] + [f"-\t{n}\t-\tno device record" for n in unclaimed]
    with open(os.path.join(server_dir, "PAIRS.tsv"), "w") as out:
        out.write("\n".join(lines) + "\n")
    for line in lines:
        print(line)
    paired = sum(1 for r in rows if r[1] != "-")
    print(f"paired {paired} of {len(rows)} device record(s); {len(unclaimed)} server record(s) unclaimed -> {os.path.join(server_dir, 'PAIRS.tsv')}")


if __name__ == "__main__":
    main()

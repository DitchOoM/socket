#!/usr/bin/env python3
"""The server's close of a WebTransport session comes after what it finished, as a real Chrome saw it on the wire.

    close-after-ack.py <Chrome net log>

For every session on a /giveandclose/ path: Chrome had every byte of the server's stream, its end included, and had sent the acknowledgement of it,
before the end of the CONNECT stream (stream 0, which carries the close) arrived. The page cannot tell: Chrome drops what the page has not read when
the close comes. The net log of a Chrome that was ended is cut in its last line, so it is read line by line. Exit 1 when a session is not in order, or
when there are not three.
"""
import json
import re
import sys

types, events = {}, []
with open(sys.argv[1], errors="replace") as log:
    for line in log:
        line = line.strip().rstrip(",")
        if line.startswith('{"constants"'):
            types = {number: name for name, number in json.loads(line + "}")["constants"]["logEventTypes"].items()}
            continue
        try:
            event = json.loads(line)
        except ValueError:
            continue
        if isinstance(event, dict) and "type" in event:
            events.append((event["source"]["id"], types.get(event["type"], ""), event.get("params", {})))

paths = {}
for source, name, params in events:
    if name == "QUIC_SESSION_WEBTRANSPORT_CLIENT_ALIVE" and "/giveandclose/" in params.get("url", ""):
        paths[source] = re.sub(r".*?//[^/]*", "", params["url"])


def whole(parts, size):
    """Whether [parts], pairs of begin and end, cover all of [size]."""
    at = 0
    for begin, end in sorted(parts):
        if begin > at:
            return False
        at = max(at, end)
    return size is not None and at >= size


def judge(source):
    """What came first in the session of [source], or why it is in order. A packet number that never came says nothing by itself: a sender skips
    some on purpose (RFC 9000 section 21.4), and lost bytes come again in another packet. So the acknowledged bytes are counted, not the packets."""
    carried, acked, size, packet = {}, set(), None, 0
    for number, name, params in events:
        if number != source:
            continue
        if name == "QUIC_SESSION_UNAUTHENTICATED_PACKET_HEADER_RECEIVED":
            packet = params["packet_number"]
        elif name == "QUIC_SESSION_ACK_FRAME_SENT":
            missing = set(params["missing_packets"])
            acked.update(p for p in carried if p <= params["largest_observed"] and p not in missing)
        elif name == "QUIC_SESSION_STREAM_FRAME_RECEIVED":
            if params["stream_id"] == 0 and params["fin"]:
                if not whole([part for parts in carried.values() for part in parts], size):
                    return False, "the close came before the whole stream"
                if not whole([part for p in acked for part in carried[p]], size):
                    return False, f"the stream's {size} bytes, the close, and not all of them acknowledged between"
                return True, f"the stream's {size} bytes, their acknowledgement, the close"
            if params["stream_id"] % 4 == 3 and params["stream_id"] != 3:
                end = params["offset"] + params["length"]
                carried.setdefault(packet, []).append((params["offset"], end))
                size = end if params["fin"] else size
    return False, "the net log has no close"


bad = 0
for source, path in sorted(paths.items()):
    good, why = judge(source)
    print(f"{'ok' if good else '::error::close-after-ack'}: {path}: {why}")
    bad += not good
if len(paths) < 3:
    print(f"::error::close-after-ack: {len(paths)} sessions on /giveandclose/ in {sys.argv[1]}, not 3")
    bad += 1
sys.exit(1 if bad else 0)

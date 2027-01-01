#!/usr/bin/env python3
"""What one interop run shows about each test, for the gate to check failure signatures against.

Usage: quic-interop-evidence.py <runner logs dir> <direction> <peer> <out.json> [<retry logs dir>]

The runner writes <logs>/<server>_<client>/<test>/ with the two endpoints' logs and its own output.txt. Two
sources are read, both written by something this repository controls or the runner itself:
  - our endpoint's qlog (quiche's, under <our side>/qlog/*.sqlog): one record per connection with the
    transport parameters each side set, the MAX_STREAMS we sent, the highest stream the peer opened, the
    source connection id lengths of the peer's Initial packets and the CONNECTION_CLOSE frames we sent;
  - the runner's output.txt: each container's exit code, our client's MIGRATION-SUMMARY line (its typed
    move results) when it migrated, the runner's handshake count and time limit, what the simulator did
    with each datagram addressed to our endpoint, and how many of the peer's datagrams a drop-list scenario
    (`droplist --drops_to_server=...`) dropped.

Each connection's "qlog_end" says whether its qlog is "whole" or "truncated" (cut off mid-record, as a process that
exits before the connection is freed leaves it); a truncated qlog's missing close, FIN or acknowledgement is unknown.

Per connection the qlog also gives what the peer sent in the handshake spaces, how many contiguous Initial
CRYPTO bytes arrived, when we last heard from it, how the connection ended, what was still in flight then, how
many PTO expiries passed with nothing sent, the peer-opened streams that never received a FIN, the streams we answered and how fast, when our first stream data
went out, when the peer first acknowledged it, when its HANDSHAKE_DONE arrived, and every RESET_STREAM the peer
sent with how many copies of that stream's first bytes we had sent. After our last receipt it also gives how our
retransmission timer behaved: how many probe bursts left out a packet number space that still had CRYPTO or
STREAM data unacknowledged (RFC 9002 §6.2.4), and how many came later than one PTO, doubled per expiry, after
the send before them (or the connection ended past such an expiry with data in flight).

A third source, the simulator's captures (sim/trace_node_left.pcap on the client's side of the link,
trace_node_right.pcap on the server's), ties each connection to its UDP 4-tuple through the source connection id
of our long-header packets, which travels in the clear (the peer's datagrams are those addressed to a connection id
of ours). Its "wire" record says what the peer sent between our last receipt and the connection's end and how much
of it reached us unchanged in a space we held keys for, and how many of the peer's packets reached us unchanged while
we held their space's keys, with no logged receipt while a later packet of that space was read: a packet we should have read and did not;
"ours_sent" counts our datagrams on the tuple over the whole connection. A peer report tied to the tuple (the stock
quiche client names its local port before it gives up on requests) is "peer_gave_up_requests". "peer_handshake_timeouts"
lists, for each connection id this connection addressed the lsquic client by whose handshake timer expired in its log,
how many packets the client says it received on that connection. "our_unacked_streams" lists each stream of ours whose FIN we sent and whose bytes no received ACK wholly covered: its final
size, whether our frames cover every byte, the unacknowledged byte count and the fewest packets that carried any of those
bytes. "peer_connections" (a server test with the stock quiche client's log) lists that client's connections in start
order with whether each sent a CLOSE and logged "connection closed" (its draining over); a connection of ours tied to its
port carries "peer_finished_connection" (the client closed it and did not give up on it). The runner's "missing_downloads" counts the files it
found missing and its "short_downloads" lists those that arrived partly (file name, expected and downloaded bytes); "requests_served" pairs each
request path with the session id (the qlog's name) our server printed for it. Per test, "peer_new_destinations" lists each address a peer server sent to after its first,
with whether its first datagram there (its PATH_CHALLENGE at a rebinding or our move) reached the client-side capture.
"peer_backend_unanswered" lists the requests a haproxy server's log shows its backend closing with no response.
"peer_recv_failures" lists the packets the stock quiche server's own log says it failed to process (the error's name), and
"peer_sent_closes" the CONNECTION_CLOSE frames its own qlog shows it sending (error code and space).
Each destination also carries "peer_bytes" and "our_bytes": the UDP payload bytes the server-side capture shows the
peer sending there and receiving from there before its first stateless reset, the measure of RFC 9000 §8's
anti-amplification limit. A connection's "peer_stateless_resets" counts the peer's datagrams on our side of the link
that end in a stateless reset token it gave that connection (RFC 9000 §10.3), with the sequence numbers of the ids
those tokens came with; the tokens themselves are read from our qlog and never written out.

"peer_idle_timeout_ms" in a connection's wire record is the idle limit the PEER ran by, not ours: how long before its close the peer's
own qlog shows the last event that restarted its idle timer (a readable packet received, or its first ack-eliciting send after the
last one), for a peer connection it closed on its idle or handshake timer, found by the connection's UDP port. A peer that left no
such close has the handshake limit of PEER_HANDSHAKE_IDLE_MS (a table by peer, only for a connection of ours that never held 1-RTT
keys); a peer in neither has none, and the verdict then judges it by the connection's own limit.

"peer_unfinished_requests" (the stock quiche client, a run of one connection) lists each request stream that never got its FIN: the bytes
of it that arrived and the length of the request line that client's own log says it wrote there.

A test run under a scenario that drops or corrupts datagrams at random (the runner's "Using scenario:" line) also gets a
"ledger" (quic-interop-ledger.py): every datagram each side sent per connection, what the link did with it, and the frames it
carried, read from both captures with the key logs; "late_probe_windows" and the wire's "capture_minus_qlog_ms" tie our qlog
to it. quic-interop-verdict.py judges the failure from them. A ledger that cannot be built is {"missing": reason}.

"moves" lists what became of each move our migrating client made, and for one that was not carried how many
PATH_CHALLENGEs left for it.

"peer_relinked_paths" lists the paths a stock quiche server's log shows it giving another of our connection ids.

The output maps test -> {"connections": [...], "exits": {"client": n, "server": n}, "migrations": [...]}. A
connection, exit or summary the logs do not show is absent, never written as a placeholder. A test the cell's job
ran again (the runner's retry logs, the optional fifth argument) carries the retry attempt's own record of the same
shape under "retry"; the top-level fields are always the first attempt's.
"""
import collections
import datetime
import json
import os
import re
import shutil
import struct
import subprocess
import sys

SCENARIO_LINE = re.compile(r"\bUsing scenario: (\S+)")
WRONG_CONTENT = re.compile(r"File contents of .* do not match")
EXIT_LINE = re.compile(r"\b(client|server|sim) exited with code (\d+)")
HANDSHAKES = re.compile(r"Expected (?:exactly )?(\d+) handshakes?\. Got: (\d+)")
TIME_LIMIT = re.compile(r"took longer than (\d+)s")
UNANSWERED_PATH_CHALLENGE = re.compile(r"PATH_CHALLENGE without a PATH_RESPONSE: \[(.*)\]")
NO_PATH_CHALLENGE = re.compile(r"First server packet on new path .* did not contain a PATH_CHALLENGE frame")
EMPTY_DOWNLOAD = re.compile(r"doesn't match\. Original: \d+ bytes, downloaded: 0 bytes")
EMPTY_DOWNLOAD_FILE = re.compile(r"File size of \S*?([^/\s]+) doesn't match\. Original: \d+ bytes, downloaded: 0 bytes")
SIM_REBINDING = re.compile(r"\brebinding: ([\d.]+:\d+) -> ([\d.]+:\d+)")
SIM_UNKNOWN_BINDING = re.compile(r"unknown binding for destination ([\d.]+:\d+), dropping packet")
QUICHE_PATH_RELINKED = re.compile(r"path ID (\d+) changed DCID: old seq num (\d+) new seq num (\d+)")
QUICHE_SERVER_RECV_FAILED = re.compile(r"\bERROR quiche_server\] [0-9a-f]{20,} recv failed: (\w+)")
NGINX_NO_CLIENT_ID = re.compile(r"quic no available client ids for new path")
DOWNLOADS_VERIFIED = re.compile(r"Check of downloaded files succeeded\.")
DOWNLOAD_CHECK_FAILED = re.compile(r"Missing files|File size of .* doesn't match|File contents of .* do not match")
MISSING_FILES = re.compile(r"Missing files: \[(.*)\]")
LSQUIC_HANDSHAKE_TIMEOUT = re.compile(r"\[QUIC:([0-9A-Fa-f]+)\] alarmset: ring expired HANDSHAKE alarm")
LSQUIC_RECEIVED = re.compile(r"\[QUIC:([0-9A-Fa-f]+)\] conn: received (\d+) packets")
SHORT_DOWNLOAD = re.compile(r"File size of \S*?([^/\s]+) doesn't match\. Original: (\d+) bytes, downloaded: (\d+) bytes")
SIM_DATAGRAM = re.compile(r"\b(Forwarding|Corrupting|Dropping) \d+ bytes [\d.]+:(\d+) -> ([\d.]+):(\d+)")
SIM_DROPLIST = re.compile(r"\bDropping packet \d+ \(\d+ bytes\) from ([\d.]+)")
OUR_ADDRESS = {"client": "193.167.0.100", "server": "193.167.100.100"}
PEER_ADDRESS = {"client": OUR_ADDRESS["server"], "server": OUR_ADDRESS["client"]}
MIGRATION_SUMMARY = re.compile(r"MIGRATION-SUMMARY attempted=(\d+) succeeded=(\d+)(?:.*?firstUnmoved=move \d+: (\w+))?")
MIGRATION_MOVE = re.compile(r"MIGRATION move=(\d+) afterBytes=\d+ result=(\w+)(?: port=(\d+))?")
MOVED = "Succeeded"
# The results of a move our client let pass without opening a path (CoreMoves.kt's UnmovedWhy): it has no probe to send.
REFUSED_BEFORE_A_PROBE = ("PeerForbids", "NoSpareConnectionId")
PEER_IDLE_TIMEOUT = re.compile(r"connection timed out after [\d.]+s and only completed (\d+)/(\d+) requests")
QUICHE_CLIENT_REQUEST = re.compile(r'sending HTTP request "(GET /\S+?)\\r\\n"')
PEER_IDLE_REQUEST_FAILED = re.compile(r"Request \S+ failed: .*IdleTimerExpired")
PEER_FAILED_REQUEST_PATH = re.compile(r"Request (/\S+) failed: .*IdleTimerExpired")
ONE_RTT_OVERRUN = re.compile(r"Client sent too much data in 1-RTT packets")
NEQO_CLIENT_EVENT = re.compile(r"\[Client ([0-9a-f]+)\] (Enabled 0-RTT|Rx ACK space=ap\b|Lost: Stream\()")
OUR_SERVER_REQUEST = re.compile(r"\bREQUEST session=([0-9a-f]+) path=(/\S+)")
HAPROXY_TRACE_TIME = re.compile(r"^<\d+>(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d+)\+00:00 ")
HAPROXY_SESSION_EVENT = re.compile(r"^([0-9a-f]{8}):(fe\.clireq|be\.srvrep|be\.closed)\[[^\]]*\]:?\s*(?:GET (/\S+))?")
TRANSPORT_SPACE = "transport"
# The idle limit a peer applies to a handshake that has not completed, for the peer whose own qlog names none (quic-go closes a
# handshake that idles for 5 s: HandshakeIdleTimeout), by the peer's name in the evidence.
PEER_HANDSHAKE_IDLE_MS = {"quic-go": 5000.0}
PEER_CLOSE_TRIGGERS = ("idle_timeout", "handshake_timeout")
NOT_ACK_ELICITING = ("ack", "padding", "connection_close")
RESET_TOKEN_LENGTH = 16
SMALLEST_STATELESS_RESET = 21  # RFC 9000 §10.3: 5 unpredictable bytes before the token
LONG_HEADER = 0x80


RANDOM_SCENARIOS = ("drop-rate", "corrupt-rate")  # what the simulator's scenario is called in the runner's output
_LEDGER = []


def ledger_module():
    """quic-interop-ledger.py, loaded once from beside this script."""
    if not _LEDGER:
        import importlib.util
        here = os.path.dirname(os.path.abspath(__file__))
        spec = importlib.util.spec_from_file_location("quic_interop_ledger", os.path.join(here, "quic-interop-ledger.py"))
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        _LEDGER.append(module)
    return _LEDGER[0]


def our_side(direction):
    return "server" if "our-server" in direction else "client"


def peer_bidi_remainder(side):
    """Stream ids the peer opens bidirectionally: client-initiated are 0 mod 4, server-initiated 1 mod 4."""
    return 0 if side == "server" else 1


def qlog_records(path):
    with open(path, errors="replace") as f:
        for line in f:
            line = line.strip().lstrip("\x1e")
            if not line:
                continue
            try:
                yield json.loads(line)
            except json.JSONDecodeError:
                continue


QLOG_WHOLE, QLOG_TRUNCATED = "whole", "truncated"


def qlog_end(path):
    """Whether quiche wrote the qlog out: "whole" when its last record ends with a newline and parses, "truncated" when
    the file stops mid-record or is empty (the process ended before the connection was freed, which is when quiche
    flushes it). A truncated qlog's last events are missing: what it does not show (a close, a FIN, an acknowledgement)
    is unknown, not absent."""
    with open(path, "rb") as f:
        text = f.read().decode(errors="replace")
    records = [r.strip().lstrip("\x1e") for r in text.split("\n")]
    records = [r for r in records if r]
    if not text.endswith("\n") or not records:
        return QLOG_TRUNCATED
    try:
        json.loads(records[-1])
    except json.JSONDecodeError:
        return QLOG_TRUNCATED
    return QLOG_WHOLE


def acked(ranges, packet_number):
    """Whether a qlog ACK frame's acked_ranges ([[n]] or [[low, high]] entries) cover packet_number."""
    return any(r and r[0] <= packet_number <= r[-1] for r in ranges)


def contiguous_end(ranges):
    """How far from offset 0 the (start, end) byte ranges cover without a gap."""
    end = 0
    for start, stop in sorted(ranges):
        if start > end:
            break
        end = max(end, stop)
    return end


APPLICATION_SPACES = ("1RTT", "0RTT")  # one packet number space, which one ACK frame covers


def unacked_streams(sent, acked_pns, reset):
    """Each stream of ours whose FIN we sent and whose bytes a received ACK did not wholly cover, from its STREAM frames
    {stream_id: [(packet number, start, end, fin)]} and the application packet numbers acknowledged: its final size, whether
    our frames cover every byte up to it, how many bytes no acknowledged packet carried, the fewest times we sent any of
    those bytes (a packet carrying a range counts once) and whether we reset it. A stream we never finished is not listed."""
    out = []
    for stream_id, frames in sorted(sent.items()):
        finals = [end for _, _, end, fin in frames if fin]
        if not finals:
            continue
        final = max(finals)
        covered = [(start, end) for pn, start, end, _ in frames if pn in acked_pns]
        gaps, at = [], 0
        for start, end in merged(covered):
            if start > at:
                gaps.append((at, start))
            at = max(at, end)
        if at < final:
            gaps.append((at, final))
        if not gaps:
            continue
        out.append({
            "stream_id": stream_id,
            "final_size": final,
            "sent_whole": contiguous_end([(s, e) for _, s, e, _ in frames]) >= final,
            "unacked_bytes": sum(hi - lo for lo, hi in gaps),
            "unacked_ranges": [[lo, hi] for lo, hi in gaps],
            "min_sends_of_unacked": min_sends(frames, gaps),
            "reset_by_us": stream_id in reset,
        })
    return out


def ptos_that_left_out(stream, frames, expiries_before, expiries):
    """How many of our [expiries] PTOs expired after the last packet that carried any byte of [stream] (an entry of
    unacked_streams, its [frames]) still unacknowledged: their probes all left the stream out. [expiries_before] counts
    the expiries before each packet number."""
    carried = [
        expiries_before[pn] for pn, start, end, fin in frames
        if (fin and stream["final_size"] == 0) or any(start < hi and lo < end for lo, hi in stream["unacked_ranges"])
    ]
    return expiries - max(carried, default=expiries)


def min_sends(frames, gaps):
    """The fewest packets of [frames] (pn, start, end, fin) that carry any one byte inside [gaps]."""
    cuts = sorted({b for lo, hi in gaps for b in (lo, hi)} | {b for _, s, e, _ in frames for b in (s, e)})
    counts = []
    for a, b in zip(cuts, cuts[1:]):
        if any(lo <= a and b <= hi for lo, hi in gaps):
            counts.append(len({pn for pn, s, e, _ in frames if s <= a and b <= e}))
    return min(counts) if counts else 0


def connection_facts(path, side):
    facts = {
        "qlog": os.path.basename(path),
        "qlog_end": qlog_end(path),
        "local_initial_max_streams_bidi": 0,
        "remote_disable_active_migration": False,
        "remote_active_connection_id_limit": 0,
        "peer_unasked_retirements": 0,
        "peer_source_cid_lengths": [],
        "max_streams_bidi_sent": 0,
        "peer_bidi_streams_opened": 0,
        "local_closes": [],
        "peer_closes": [],
        "rx_packets": 0,
        "rx_0rtt_packets": 0,
        "dropped_0rtt_packets": 0,
        "rx_initial_crypto": 0,
        "rx_initial_acks": 0,
        "rx_handshake_crypto": 0,
        "rx_handshake_acks": 0,
        "tx_crypto": 0,
        "tx_after_last_rx": 0,
        "pto_expiries_after_last_tx": 0,
        "bytes_in_flight_at_end": 0,
        "bytes_in_flight_before_close": 0,
        "longest_wait_in_flight_ms": 0.0,
        "fin_sent_streams": 0,
        "peer_resets": [],
        "path_challenges_rx": 0,
        "path_responses_tx": 0,
        "path_challenges_tx": 0,
        "path_responses_rx": 0,
    }
    remainder = peer_bidi_remainder(side)
    first_rx, first_tx, fin_sent, copies = {}, {}, set(), {}
    fin_rx, reset_rx = set(), set()
    initial_crypto = []
    initial_rx, initial_acked = set(), set()
    stream_packets = set()
    last_tx = -1.0
    closing = False
    retire_prior_to_sent = 0
    sent_streams, sent_resets = {}, set()
    acked_application = set()
    rx_ranges, rx_final = {}, {}  # per stream: the byte ranges we received, and the final size once a FIN arrived
    rx_pns, acked_by_us = set(), set()  # application packet numbers of the peer's that we received and that our ACKs covered
    new_ids_sent, retired_by_peer = set(), set()  # sequence numbers of our NEW_CONNECTION_IDs and of the ids the peer retired
    pto_count, expiries, expiries_before = 0, 0, {}  # quiche's count, the times it rose, and those before each packet
    for record in qlog_records(path):
        name = record.get("name", "")
        data = record.get("data") or {}
        timed = isinstance(record.get("time"), (int, float))
        at = float(record["time"]) if timed else 0.0
        if timed:
            facts["end_ms"] = at
        if name.endswith("recovery_metrics_updated") and "bytes_in_flight" in data:
            facts["bytes_in_flight_at_end"] = int(data["bytes_in_flight"])
            if not closing:
                facts["bytes_in_flight_before_close"] = int(data["bytes_in_flight"])
        if name.endswith("packet_sent") and any(f.get("frame_type") == "connection_close" for f in data.get("frames") or []):
            closing = True  # what we still had in flight is judged before our CONNECTION_CLOSE, not with it
        if name.endswith("recovery_metrics_updated") and "pto_count" in data:
            expiries += not closing and int(data["pto_count"]) > pto_count
            pto_count = int(data["pto_count"])
        if name.endswith("recovery_metrics_updated") and int(data.get("pto_count", 0)) > 0:
            facts["pto_expiries_after_last_tx"] += 1
        if name.endswith("connection_closed") and data.get("reason"):
            facts["close_reason"] = data["reason"]
        if name.endswith("packet_dropped") and (data.get("header") or {}).get("packet_type") == "0RTT":
            facts["dropped_0rtt_packets"] += 1
        if name.endswith("packet_received"):
            facts["rx_packets"] += 1
            facts["last_rx_ms"] = at
            facts["tx_after_last_rx"] = 0
            space = (data.get("header") or {}).get("packet_type", "")
            facts["rx_0rtt_packets"] += space == "0RTT"
            frames = {f.get("frame_type") for f in data.get("frames") or []}
            if space in APPLICATION_SPACES and "packet_number" in (data.get("header") or {}):
                rx_pns.add(int(data["header"]["packet_number"]))
            if space == "initial" and "packet_number" in (data.get("header") or {}):
                initial_rx.add(int(data["header"]["packet_number"]))
            if space in ("initial", "handshake"):
                facts[f"rx_{space}_crypto"] += "crypto" in frames
                facts[f"rx_{space}_acks"] += "ack" in frames
            for frame in data.get("frames") or []:
                if frame.get("frame_type") == "ack" and space in APPLICATION_SPACES:
                    for r in frame.get("acked_ranges") or []:
                        if r:
                            acked_application.update(range(int(r[0]), int(r[-1]) + 1))
                if frame.get("frame_type") == "crypto" and space == "initial":
                    length = int(frame.get("length", (frame.get("raw") or {}).get("payload_length", 0)))
                    offset = int(frame.get("offset", 0))
                    initial_crypto.append((offset, offset + length))
                elif frame.get("frame_type") == "handshake_done":
                    facts.setdefault("handshake_done_rx_ms", at)
                elif frame.get("frame_type") == "path_challenge":
                    facts["path_challenges_rx"] += 1
                elif frame.get("frame_type") == "path_response":
                    facts["path_responses_rx"] += 1
                elif frame.get("frame_type") == "ack" and space == "1RTT" and "first_stream_ack_ms" not in facts:
                    if any(acked(frame.get("acked_ranges") or [], n) for n in stream_packets):
                        facts["first_stream_ack_ms"] = at
                if frame.get("frame_type") == "stream":
                    first_rx.setdefault(int(frame.get("stream_id", 0)), at)
                    if frame.get("fin"):
                        fin_rx.add(int(frame.get("stream_id", 0)))
                    start = int(frame.get("offset", 0))
                    end = start + int(frame.get("length", (frame.get("raw") or {}).get("payload_length", 0)))
                    rx_ranges.setdefault(int(frame.get("stream_id", 0)), []).append((start, end))
                    if frame.get("fin"):
                        rx_final[int(frame.get("stream_id", 0))] = end
                elif frame.get("frame_type") == "reset_stream":
                    reset_rx.add(int(frame.get("stream_id", 0)))
                    facts["peer_resets"].append(
                        {"stream_id": int(frame.get("stream_id", 0)), "final_size": int(frame.get("final_size", 0))}
                    )
        elif name.endswith("packet_sent"):
            facts["tx_after_last_rx"] += 1
            facts["pto_expiries_after_last_tx"] = 0
            header = data.get("header") or {}
            if header.get("packet_type") == "initial":
                for frame in data.get("frames") or []:
                    if frame.get("frame_type") == "ack":
                        for r in frame.get("acked_ranges") or []:
                            if r:
                                initial_acked.update(range(int(r[0]), int(r[-1]) + 1))
            if header.get("packet_type") in APPLICATION_SPACES:
                for frame in data.get("frames") or []:
                    if frame.get("frame_type") == "ack":
                        for r in frame.get("acked_ranges") or []:
                            if r:
                                acked_by_us.update(range(int(r[0]), int(r[-1]) + 1))
            carries_stream = any(f.get("frame_type") == "stream" for f in data.get("frames") or [])
            if carries_stream and header.get("packet_type") == "1RTT" and "packet_number" in header:
                stream_packets.add(int(header["packet_number"]))
            facts["tx_crypto"] += any(f.get("frame_type") == "crypto" for f in data.get("frames") or [])
            # How long we waited to send again while data was in flight: our own retransmission timer's gaps.
            if last_tx >= 0 and facts["bytes_in_flight_at_end"] > 0:
                facts["longest_wait_in_flight_ms"] = max(facts["longest_wait_in_flight_ms"], at - last_tx)
            last_tx = at
            for frame in data.get("frames") or []:
                if frame.get("frame_type") == "handshake_done":
                    facts.setdefault("handshake_done_sent_ms", at)
                if frame.get("frame_type") == "reset_stream":
                    sent_resets.add(int(frame.get("stream_id", 0)))
                if frame.get("frame_type") == "path_response":
                    facts["path_responses_tx"] += 1
                if frame.get("frame_type") == "path_challenge":
                    facts["path_challenges_tx"] += 1
                if frame.get("frame_type") == "stream":
                    stream_id = int(frame.get("stream_id", 0))
                    if header.get("packet_type") in APPLICATION_SPACES and "packet_number" in header:
                        expiries_before[int(header["packet_number"])] = expiries
                        start = int(frame.get("offset", 0))
                        length = int(frame.get("length", (frame.get("raw") or {}).get("payload_length", 0)))
                        sent_streams.setdefault(stream_id, []).append((int(header["packet_number"]), start, start + length, bool(frame.get("fin"))))
                    first_tx.setdefault(stream_id, at)
                    if frame.get("fin"):
                        fin_sent.add(stream_id)
                    if int(frame.get("offset", 0)) == 0:
                        copies[stream_id] = copies.get(stream_id, 0) + 1
        if name.endswith("parameters_set"):
            if data.get("initiator") == "local" and "initial_max_streams_bidi" in data:
                facts["local_initial_max_streams_bidi"] = int(data["initial_max_streams_bidi"])
            if data.get("initiator") == "remote" and "disable_active_migration" in data:
                facts["remote_disable_active_migration"] = bool(data["disable_active_migration"])
            if data.get("initiator") == "remote" and "active_connection_id_limit" in data:
                facts["remote_active_connection_id_limit"] = int(data["active_connection_id_limit"])
        elif name.endswith("packet_sent"):
            for frame in data.get("frames") or []:
                kind = frame.get("frame_type")
                if kind == "new_connection_id":
                    retire_prior_to_sent = max(retire_prior_to_sent, int(frame.get("retire_prior_to", 0)))
                    new_ids_sent.add(int(frame.get("sequence_number", 0)))
                elif kind == "max_streams" and frame.get("stream_type") == "bidirectional":
                    facts["max_streams_bidi_sent"] = max(facts["max_streams_bidi_sent"], int(frame.get("maximum", 0)))
                elif kind == "connection_close":
                    facts["local_closes"].append(
                        {"space": frame.get("error_space", ""), "code": int(frame.get("error_code", 0))}
                    )
        elif name.endswith("packet_received"):
            facts["peer_closes"] += [
                {"space": f.get("error_space", ""), "code": int(f.get("error_code", 0))}
                for f in data.get("frames") or [] if f.get("frame_type") == "connection_close"
            ]
            header = data.get("header") or {}
            if header.get("packet_type") == "initial" and "scil" in header and int(header["scil"]) not in facts["peer_source_cid_lengths"]:
                facts["peer_source_cid_lengths"].append(int(header["scil"]))
            for frame in data.get("frames") or []:
                # A retirement of an id of ours that no Retire Prior To we had sent asked for (RFC 9000 §19.16).
                if frame.get("frame_type") == "retire_connection_id":
                    retired_by_peer.add(int(frame.get("sequence_number", 0)))
                if frame.get("frame_type") == "retire_connection_id" and int(frame.get("sequence_number", 0)) >= retire_prior_to_sent:
                    facts["peer_unasked_retirements"] += 1
                if frame.get("frame_type") == "stream":
                    stream_id = int(frame.get("stream_id", 0))
                    if stream_id % 4 == remainder:
                        facts["peer_bidi_streams_opened"] = max(facts["peer_bidi_streams_opened"], stream_id // 4 + 1)
    facts["fin_sent_streams"] = len(fin_sent)
    facts["new_connection_ids_tx"] = len(new_ids_sent)
    facts["peer_retired_connection_ids"] = len(retired_by_peer)
    # The bytes of each request the peer began and never finished (no FIN, no reset), from offset 0 without a gap.
    facts["peer_unfinished_stream_bytes"] = sorted(
        contiguous_end(rx_ranges.get(s, []))
        for s in first_rx
        if s % 4 == remainder and s not in fin_rx and s not in reset_rx
    )
    # The size of each request that did arrive whole, by stream: checks which request of the peer's log a stream carries.
    facts["_request_sizes"] = {s: end for s, end in rx_final.items() if s % 4 == remainder}
    facts["_unfinished_requests"] = {
        s: contiguous_end(rx_ranges.get(s, [])) for s in first_rx if s % 4 == remainder and s not in fin_rx and s not in reset_rx
    }
    # The byte ranges a finished stream of the peer's lacks below its final size: data the peer never delivered. The
    # packet numbers behind "_" names stay in this process: gap_sends() turns them into what the peer's own qlog says.
    gaps = []
    for stream_id, final in sorted(rx_final.items()):
        at = 0
        for start, end in merged(rx_ranges[stream_id]):
            if start > at:
                gaps.append((stream_id, at, start))
            at = max(at, end)
        if at < final:
            gaps.append((stream_id, at, final))
    facts["rx_stream_gaps"] = [{"stream_id": s, "range": [lo, hi]} for s, lo, hi in gaps]
    facts["_gaps"], facts["_rx_pns"], facts["_acked_by_us"] = gaps, rx_pns, acked_by_us
    facts["our_unacked_streams"] = unacked_streams(sent_streams, acked_application, sent_resets)
    for stream in facts["our_unacked_streams"]:
        stream["ptos_that_left_it_out"] = ptos_that_left_out(stream, sent_streams[stream["stream_id"]], expiries_before, expiries)
    # Initial packets we acknowledged that the qlog never shows arriving: a server's qlog opens after the datagram
    # that created the connection was processed, so that datagram's packet appears only in our acknowledgements.
    facts["rx_initial_unlogged"] = len(initial_acked - initial_rx)
    # Requests the peer opened and began but never finished: stream data arrived, no FIN and no RESET_STREAM ever did.
    facts["peer_unfinished_streams"] = len([s for s in first_rx if s % 4 == remainder and s not in fin_rx and s not in reset_rx])
    # Requests of ours (bidirectional streams we opened) whose response never finished: no FIN and no reset arrived.
    facts["our_streams_unfinished"] = len([s for s in first_tx if s % 4 == 1 - remainder and s not in fin_rx and s not in reset_rx])
    if initial_crypto:
        facts["rx_initial_crypto_end"] = contiguous_end(initial_crypto)
    if first_tx:
        facts["first_stream_tx_ms"] = min(first_tx.values())
    if copies:
        facts["max_stream_copies"] = max(copies.values())
    for reset in facts["peer_resets"]:
        reset["our_copies"] = copies.get(reset["stream_id"], 0)
    answers = [first_tx[s] - first_rx[s] for s in first_rx if s in first_tx and s % 4 == remainder]
    if answers:
        facts["max_answer_ms"] = max(answers)
    requests = [first_rx[s] for s in first_rx if s % 4 == remainder]
    if requests:
        facts["first_request_ms"] = min(requests)
    # One close per connection is what is judged; quiche repeats it in every packet of the closing period.
    facts["local_closes"] = [dict(t) for t in {tuple(sorted(c.items())) for c in facts["local_closes"]}]
    facts["peer_closes"] = [dict(t) for t in {tuple(sorted(c.items())) for c in facts["peer_closes"]}]
    return facts


CAPTURE = {"client": "trace_node_left.pcap", "server": "trace_node_right.pcap"}
PCAPNG_SECTION, PCAPNG_INTERFACE, PCAPNG_PACKET = 0x0A0D0D0A, 1, 6
LINKTYPE_ETHERNET, ETHERTYPE_IPV4, IPPROTO_UDP = 1, 0x0800, 17
LONG_SPACE = {0: "initial", 1: "0RTT", 2: "handshake"}
# A qlog time and a capture time of the same datagram differ by the scheduling between them; closer than this
# to a boundary, a datagram is judged on neither side of it.
WIRE_SLACK_MS = 5.0
# How long after a datagram reached our side our endpoint may take to log reading it.
READ_LAG_MS = 250.0
# A burst of probes: our ack-eliciting packets sent this close together answer one timer expiry. The core paces a
# probe's packets (RFC 9002 §7.7), a few ms apart when the smoothed RTT is long, so the window is the expiry's own.
BURST_MS = 10.0
# A burst this soon after our qlog shows the PTO count rise is that expiry's probe.
EXPIRY_TO_PROBE_MS = 10.0
# A probe is late when it waits longer than its PTO times this, plus PTO_SLACK_MS (max_ack_delay, timer slack).
PTO_TOLERANCE, PTO_SLACK_MS = 1.1, 50.0
DEFAULT_MAX_ACK_DELAY_MS = 25.0  # RFC 9000 §18.2
NOT_ACK_ELICITING = {"ack", "padding", "connection_close"}
QUICHE_CLIENT_CONNECTING = re.compile(r"connecting to \S+ from \S+:(\d+) with scid ([0-9a-f]+)")
QUICHE_CLIENT_CLOSE_SENT = re.compile(r"\b([0-9a-f]{20,}) tx frm (?:APPLICATION|CONNECTION)_CLOSE\b")
QUICHE_CLIENT_CLOSED = re.compile(r"connection closed, .*local_addr=[^ ]*:(\d+) ")


def read_capture(path):
    """[(time ms, source address, source port, destination address, destination port, UDP payload)] of a pcapng
    file's IPv4 UDP datagrams; [] when the file is absent."""
    if not os.path.exists(path):
        return []
    with open(path, "rb") as f:
        data = f.read()
    out, divisors, endian, i = [], [], "<", 0
    while i + 12 <= len(data):
        if struct.unpack_from("<I", data, i)[0] == PCAPNG_SECTION:
            endian = "<" if data[i + 8:i + 12] == b"\x4d\x3c\x2b\x1a" else ">"
            divisors = []
        kind, length = struct.unpack_from(endian + "II", data, i)
        if length < 12:
            break
        if kind == PCAPNG_INTERFACE:
            divisor, j = 10 ** 6, i + 16
            while j + 4 <= i + length - 4:
                code, size = struct.unpack_from(endian + "HH", data, j)
                if code == 0:
                    break
                if code == 9:
                    r = data[j + 4]
                    divisor = 2 ** (r & 0x7F) if r & 0x80 else 10 ** r
                j += 4 + (size + 3) // 4 * 4
            divisors.append((struct.unpack_from(endian + "H", data, i + 8)[0], divisor))
        elif kind == PCAPNG_PACKET:
            iface, high, low, captured = struct.unpack_from(endian + "IIII", data, i + 8)
            frame = data[i + 28:i + 28 + captured]
            if iface < len(divisors) and divisors[iface][0] == LINKTYPE_ETHERNET and len(frame) >= 42:
                ip = frame[14:]
                if struct.unpack_from(">H", frame, 12)[0] == ETHERTYPE_IPV4 and ip[9] == IPPROTO_UDP:
                    udp = ip[(ip[0] & 0x0F) * 4:]
                    sport, dport, ulen = struct.unpack_from(">HHH", udp, 0)
                    at = ((high << 32) | low) * 1000.0 / divisors[iface][1]
                    out.append((at, ".".join(map(str, ip[12:16])), sport, ".".join(map(str, ip[16:20])), dport, bytes(udp[8:ulen])))
        i += length
    return out


def varint(buf, at):
    """(value, next offset) of the QUIC variable-length integer at buf[at]."""
    size = 1 << (buf[at] >> 6)
    value = buf[at] & 0x3F
    for b in buf[at + 1:at + size]:
        value = (value << 8) | b
    return value, at + size


def wire_packets(payload, short_dcid_length):
    """[(space, destination connection id, source connection id or b"")] of the QUIC packets coalesced in one
    datagram, read from their unprotected header fields alone; a short header (1-RTT) runs to the datagram's end."""
    out, at = [], 0
    try:
        while at < len(payload) and any(payload[at:]):
            first = payload[at]
            if not first & 0x80:
                out.append(("1RTT", payload[at + 1:at + 1 + short_dcid_length], b""))
                break
            dcid = payload[at + 6:at + 6 + payload[at + 5]]
            scid_at = at + 6 + payload[at + 5]
            scid = payload[scid_at + 1:scid_at + 1 + payload[scid_at]]
            space = LONG_SPACE.get((first >> 4) & 3)
            if space is None or struct.unpack_from(">I", payload, at + 1)[0] == 0:
                break  # Retry or Version Negotiation: no packet number space
            p = scid_at + 1 + payload[scid_at]
            if space == "initial":
                token, p = varint(payload, p)
                p += token
            length, p = varint(payload, p)
            out.append((space, dcid, scid))
            at = p + length
    except (IndexError, struct.error):
        pass
    return out


def our_connection_ids(records):
    """(our first source connection id, every id the peer may address this connection by: that one, those we
    issued in NEW_CONNECTION_ID, and the original destination id a client chose for our server)."""
    scid, ids = None, set()
    for r in records:
        data = r.get("data") or {}
        name = r.get("name", "")
        if name.endswith("packet_sent"):
            if scid is None and (data.get("header") or {}).get("scid"):
                scid = bytes.fromhex(data["header"]["scid"])
            ids.update(bytes.fromhex(f["connection_id"]) for f in data.get("frames") or []
                       if f.get("frame_type") == "new_connection_id" and f.get("connection_id"))
        elif name.endswith("parameters_set") and data.get("initiator") == "local" and data.get("original_destination_connection_id"):
            ids.add(bytes.fromhex(data["original_destination_connection_id"]))
    if scid is not None:
        ids.add(scid)
    return scid, ids


def peer_connection_ids(records):
    """Every id our endpoint may address the peer by on this connection: the destination ids of our long-header packets
    and those the peer issued in NEW_CONNECTION_ID."""
    ids = set()
    for r in records:
        data = r.get("data") or {}
        name = r.get("name", "")
        if name.endswith("packet_sent") and (data.get("header") or {}).get("dcid"):
            ids.add(bytes.fromhex(data["header"]["dcid"]))
        elif name.endswith("packet_received"):
            ids.update(bytes.fromhex(f["connection_id"]) for f in data.get("frames") or []
                       if f.get("frame_type") == "new_connection_id" and f.get("connection_id"))
    return ids


def wire_facts(records, side, facts, captures):
    """The connection's record on the wire, or None when the captures do not show it: its datagrams are those on
    its UDP 4-tuple addressed to a connection id of ours (a peer may reuse a port across connections)."""
    ours, theirs = OUR_ADDRESS[side], PEER_ADDRESS[side]
    our_capture, peer_capture = captures[side], captures["server" if side == "client" else "client"]
    scid, ids = our_connection_ids(records)
    first_tx = next((float(r["time"]) for r in records if r.get("name", "").endswith("packet_sent") and isinstance(r.get("time"), (int, float))), None)
    if scid is None or first_tx is None:
        return None
    first_ours = next((d for d in our_capture if d[1] == ours and any(p[2] == scid for p in wire_packets(d[5], len(scid)))), None)
    if first_ours is None:
        return None
    _, _, our_port, _, peer_port, _ = first_ours
    offset = first_ours[0] - first_tx  # capture ms minus qlog ms
    windows = key_windows(records, side)

    def from_peer(d):
        packets = wire_packets(d[5], len(scid))
        return d[1] == theirs and d[2] == peer_port and d[4] == our_port and bool(packets) and packets[0][1] in ids

    arrived = collections.defaultdict(list)
    for d in our_capture:
        if from_peer(d):
            arrived[d[5]].append(d[0] - offset)
    theirs_ids = peer_connection_ids(records)
    lengths = {len(i) for i in theirs_ids}

    def to_peer(d):
        return d[1] == ours and d[2] == our_port and d[4] == peer_port and any(
            (packets := wire_packets(d[5], n)) and packets[0][1] in theirs_ids for n in lengths
        )

    reached_peer = collections.Counter(d[5] for d in peer_capture if to_peer(d))
    ours_sent_after = ours_delivered_after = 0
    for d in our_capture:
        if to_peer(d) and facts.get("last_rx_ms", float("-inf")) < d[0] - offset <= facts.get("end_ms", float("inf")):
            ours_sent_after += 1
            if reached_peer[d[5]]:
                reached_peer[d[5]] -= 1
                ours_delivered_after += 1
    delivered = []  # (arrival in qlog ms, payload) of each datagram of the peer's that reached us unchanged
    sent_after = 0
    last_rx, end = facts.get("last_rx_ms", float("-inf")), facts.get("end_ms", float("inf"))
    for d in peer_capture:
        if from_peer(d):
            sent_after += last_rx < d[0] - offset <= end
            if arrived[d[5]]:
                delivered.append((arrived[d[5]].pop(0), d[5]))
    return {
        "port": our_port if side == "client" else peer_port,
        "scid": scid.hex(),
        "capture_minus_qlog_ms": round(offset, 3),
        "peer_sent_after_last_rx": sent_after,
        "peer_delivered_after_last_rx": sum(
            1 for t, payload in delivered if last_rx + WIRE_SLACK_MS < t <= end
            for space, _, _ in wire_packets(payload, len(scid)) if readable(windows, space, t)
        ),
        "peer_packets_unread": unread_packets(records, side, sorted(delivered), len(scid)),
        "key_windows": ack_windows(records, side),
        "idle_timeout_ms": idle_timeout_ms(records),
        "our_idle_timeout_ms": idle_timeout_before_the_peers(records),
        "ours_sent_after_last_rx": ours_sent_after,
        "ours_delivered_after_last_rx": ours_delivered_after,
        "ours_sent": sum(1 for d in our_capture if to_peer(d)),
    }


def key_windows(records, side):
    """{space: (first packet of it we logged, when we discarded its keys)}: a packet of the space arriving between
    the two is one we could read. RFC 9001 §4.9: a client drops Initial keys on its first Handshake packet sent and
    Handshake keys on HANDSHAKE_DONE; a server drops Initial keys on its first Handshake packet received and
    Handshake keys once it completes (sends HANDSHAKE_DONE). Once the peer's CONNECTION_CLOSE arrives we read nothing
    more (RFC 9000 §10.2.2)."""
    first, dropped, draining = {}, {}, float("inf")
    for r in records:
        name, data = r.get("name", ""), r.get("data") or {}
        if not (name.endswith("packet_sent") or name.endswith("packet_received")) or not isinstance(r.get("time"), (int, float)):
            continue
        at, sent = float(r["time"]), name.endswith("packet_sent")
        space = (data.get("header") or {}).get("packet_type", "")
        first.setdefault(space, at)
        if space == "handshake" and sent == (side == "client"):
            dropped.setdefault("initial", at)
        kinds = {f.get("frame_type") for f in data.get("frames") or []}
        if "handshake_done" in kinds:
            dropped.setdefault("handshake", at)
        if "connection_close" in kinds and not sent:
            draining = min(draining, at)  # RFC 9000 §10.2.2: a draining endpoint reads nothing more
    return {space: (at, min(dropped.get(space, float("inf")), draining)) for space, at in first.items()}


def readable(windows, space, t):
    return space in windows and windows[space][0] < t <= windows[space][1]


def ack_windows(records, side):
    """{space: [from, to or None]} in qlog ms: a packet of the peer's that reached us outside its space's window was never
    ours to acknowledge, we held no key to read it (RFC 9001 §5.7: an endpoint may drop it, or keep it until the keys come).
    Those of key_windows, except a server's 1-RTT window starts at its first 1-RTT receipt: it sends 1-RTT packets before
    it holds the keys to read them (it has the client's Finished only afterwards)."""
    windows = dict(key_windows(records, side))
    if side == "server" and "1RTT" in windows:
        received = [
            float(r["time"]) for r in records
            if r.get("name", "").endswith("packet_received") and isinstance(r.get("time"), (int, float))
            and ((r.get("data") or {}).get("header") or {}).get("packet_type") == "1RTT"
        ]
        windows["1RTT"] = (min(received, default=float("inf")), windows["1RTT"][1])
    return {space: [lo, None if hi == float("inf") else hi] for space, (lo, hi) in windows.items()}


def unread_packets(records, side, delivered, short_dcid_length):
    """How many packets of the peer's reached us unchanged while we held their space's keys, without a logged
    receipt of that space within READ_LAG_MS (our endpoint's own scheduling), while a later packet of the same space
    that reached us was read: a gap in our reading."""
    windows, logged_rx = key_windows(records, side), collections.defaultdict(list)
    for r in records:
        if r.get("name", "").endswith("packet_received") and isinstance(r.get("time"), (int, float)):
            logged_rx[((r.get("data") or {}).get("header") or {}).get("packet_type", "")].append(float(r["time"]))
    unmatched, last_read = collections.defaultdict(list), {}
    for t, payload in delivered:
        for space, _, _ in wire_packets(payload, short_dcid_length):
            if not readable(windows, space, t):
                continue
            match = next((i for i, at in enumerate(logged_rx[space]) if t - WIRE_SLACK_MS <= at <= t + READ_LAG_MS), None)
            if match is None:
                unmatched[space].append(t)
            else:
                del logged_rx[space][match]
                last_read[space] = t
    return sum(1 for space, times in unmatched.items() for t in times if t < last_read.get(space, float("-inf")))


def idle_timeout_ms(records):
    """The connection's effective idle timeout in ms (RFC 9000 §10.1): the smaller non-zero max_idle_timeout of the two
    endpoints' transport parameters in our qlog, not less than three PTOs (the largest our recovery metrics show, without
    backoff). None when either side's parameters are not logged or neither asks for an idle timeout."""
    advertised, pto = {}, 0.0
    for r in records:
        data = r.get("data") or {}
        if r.get("name", "").endswith("parameters_set") and data.get("initiator") in ("local", "remote"):
            advertised[data["initiator"]] = data.get("max_idle_timeout")
        elif r.get("name", "").endswith("recovery_metrics_updated") and "smoothed_rtt" in data:
            pto = max(pto, float(data["smoothed_rtt"]) + max(4 * float(data.get("rtt_variance", 0)), 1.0) + DEFAULT_MAX_ACK_DELAY_MS)
    if set(advertised) != {"local", "remote"} or not all(isinstance(v, (int, float)) for v in advertised.values()):
        return None
    asked = [float(v) for v in advertised.values() if v > 0]
    return max(min(asked), 3 * pto) if asked else None


def idle_timeout_before_the_peers(records):
    """The idle timeout our endpoint ran by, in ms, while it did not have the peer's transport parameters (a handshake that never
    completed): its own (RFC 9000 §10.1), and nothing about the peer's. None when both sides' are logged ([idle_timeout_ms] says it
    then), when ours are not, or when we asked for none."""
    advertised = {}
    for r in records:
        data = r.get("data") or {}
        if r.get("name", "").endswith("parameters_set"):
            advertised[data.get("initiator")] = data.get("max_idle_timeout")
    ours = advertised.get("local")
    return float(ours) if "remote" not in advertised and isinstance(ours, (int, float)) and ours > 0 else None


def probe_detail(records, side):
    """(probe bursts after our last receipt that left out a space with unacknowledged CRYPTO or STREAM data, probe
    waits longer than PTO x 2^expiries): our retransmission timer judged against RFC 9002 §6.2 from our qlog."""
    timed = [r for r in records if isinstance(r.get("time"), (int, float))]
    if not timed:
        return 0, 0, []
    received = [float(r["time"]) for r in timed if r.get("name", "").endswith("packet_received")]
    last_rx = received[-1] if received else float("-inf")
    end = float(timed[-1]["time"])
    sent_data = collections.defaultdict(dict)  # space -> packet number -> data units
    acked_pns = collections.defaultdict(set)
    discarded = set()
    rtt, in_flight, max_ack_delay, closed = (333.0, 166.5, 0.0), 0, DEFAULT_MAX_ACK_DELAY_MS, False
    bursts = []  # [time, spaces with data in it, spaces owing data before it, rtt then, arms the timer, a timer probe]
    last_eliciting = None  # time of our last timer-arming send at or before our last receipt
    confirmed = False  # RFC 9002 §6.2.1: no Application Data PTO before the handshake is confirmed
    pto_count, expired_at = 0, float("-inf")  # quiche's expiry count, and when it last rose
    # Expiries up to our last receipt that nothing has reset: an acknowledgement resets the backoff, except at a client
    # not yet sure the server validated its address, and so does a key discard (RFC 9002 §6.2.1, A.11); a receipt
    # without an ACK keeps it (A.6).
    backoff, spaces_discarded = 0, 0
    eliciting_pns = collections.defaultdict(set)  # space -> our timer-arming packets
    flight_at_first_burst = True
    validated = side == "server"  # our client knows the server validated its address (RFC 9002 §6.2.2.1)
    for r in timed:
        name, data, at = r["name"], r.get("data") or {}, float(r["time"])
        space = ((data.get("header") or {}).get("packet_type", "")).replace("0RTT", "1RTT")
        frames = data.get("frames") or []
        kinds = {f.get("frame_type") for f in frames}
        closed |= "connection_close" in kinds
        if name.endswith("recovery_metrics_updated"):
            if int(data.get("pto_count", pto_count)) > pto_count:
                expired_at = at
                backoff += at <= last_rx
            pto_count = int(data.get("pto_count", pto_count))
            rtt = (float(data.get("smoothed_rtt", rtt[0])), float(data.get("rtt_variance", rtt[1])), rtt[2])
            in_flight = int(data.get("bytes_in_flight", in_flight))
        elif name.endswith("parameters_set") and data.get("initiator") == "remote" and "max_ack_delay" in data:
            max_ack_delay = float(data["max_ack_delay"])
        elif name.endswith("packet_received"):
            for f in frames:
                if f.get("frame_type") == "ack":
                    for r_ in f.get("acked_ranges") or []:
                        if r_:
                            acked_pns[space].update(range(int(r_[0]), int(r_[-1]) + 1))
            # RFC 9001 §4.9: a server drops Initial keys on its first Handshake packet, a client its Handshake keys
            # on HANDSHAKE_DONE.
            if space == "handshake" and side == "server":
                discarded.add("initial")
            if "handshake_done" in kinds:
                discarded.add("handshake")
                rtt = (rtt[0], rtt[1], max_ack_delay)
            validated |= "handshake_done" in kinds or (space == "handshake" and "ack" in kinds)
            confirmed |= "handshake_done" in kinds
            if "ack" in kinds and validated and at <= last_rx:
                backoff = 0
        elif name.endswith("packet_sent"):
            units = data_units(frames)
            eliciting = bool(kinds - NOT_ACK_ELICITING)
            arms = eliciting and (confirmed or space != "1RTT")
            if eliciting and at > last_rx:
                if bursts and at - bursts[-1][0] <= BURST_MS:
                    if units:
                        bursts[-1][1].add(space)
                    bursts[-1][4] |= arms
                else:
                    owed = {s for s, packets in sent_data.items() if s not in discarded and unacked(packets, acked_pns[s])}
                    if not bursts:
                        flight_at_first_burst = any(eliciting_pns[s] - acked_pns[s] for s in eliciting_pns if s not in discarded)
                    bursts.append([at, {space} if units else set(), owed, rtt, arms, at - expired_at <= EXPIRY_TO_PROBE_MS])
            elif arms:
                last_eliciting = at
            pn = (data.get("header") or {}).get("packet_number")
            if pn is not None and units:
                sent_data[space][int(pn)] = units
            if pn is not None and arms:
                eliciting_pns[space].add(int(pn))
            # RFC 9001 §4.9: a client drops Initial keys on its first Handshake packet, a server its Handshake keys
            # once its handshake completes (it sends HANDSHAKE_DONE).
            if space == "handshake" and side == "client":
                discarded.add("initial")
            if "handshake_done" in kinds:
                discarded.add("handshake")
                rtt = (rtt[0], rtt[1], max_ack_delay)
                confirmed = True
        if at <= last_rx and len(discarded) > spaces_discarded:
            backoff, spaces_discarded = 0, len(discarded)
    # Each ack-eliciting send re-arms the timer (RFC 9002 §6.2.1), a 1-RTT one only once the handshake is confirmed.
    # A burst our qlog shows right after an expiry is the timer's probe, judged by when it came and what it carried;
    # any other is a send of the connection's own (an answer, a NEW_CONNECTION_ID). A timer that should have fired
    # and did not shows as the next burst, or the end, coming late.
    # The PTO is the one the RTT estimate gives when the timer fires: samples taken after the send re-arm it.
    missing = late = 0
    windows = []  # [when the probe was due, when it came (or the connection ended)], qlog ms, of each late one
    if last_eliciting is not None:
        # With nothing ack-eliciting in flight, a client the server has not yet validated arms its anti-deadlock
        # timer from now (RFC 9002 §6.2.2.1, A.8): from its last receipt.
        ref, expiries = (max(last_eliciting, last_rx) if not validated and not flight_at_first_burst else last_eliciting), backoff
        for at, carried, owed, before, arms, probe in bursts:
            due = backed_off(pto_ms(before), expiries)
            if probe:
                missing += bool(owed - carried)
                if at - ref > due * PTO_TOLERANCE + PTO_SLACK_MS:
                    late += 1
                    windows.append([round(ref + due, 3), round(at, 3)])
                expiries += 1
            if arms:
                ref = at
        if in_flight > 0 and not closed and end - ref > backed_off(pto_ms(rtt), expiries) * PTO_TOLERANCE + PTO_SLACK_MS:
            late += 1
            windows.append([round(ref + backed_off(pto_ms(rtt), expiries), 3), round(end, 3)])
    return missing, late, windows


def probe_facts(records, side):
    """(probe bursts that left out a space with data owed, late probes) of probe_detail."""
    return probe_detail(records, side)[:2]


def data_units(frames):
    """[(key, first byte, end)] of the CRYPTO and STREAM data a packet's frames carry; a bare FIN counts one byte."""
    units = []
    for f in frames:
        if f.get("frame_type") not in ("crypto", "stream"):
            continue
        off = int(f.get("offset", 0))
        size = int(f.get("length", (f.get("raw") or {}).get("payload_length", 0)))
        key = "crypto" if f["frame_type"] == "crypto" else ("stream", int(f.get("stream_id", 0)))
        units.append((key, off, off + max(size, 1 if f.get("fin") else 0)))
    return units


def backed_off(pto, expiries):
    """PTO x 2^expiries (RFC 9002 §6.2.1). A backoff never reset (a client not sure its address was validated keeps
    it) can pass a double's range: that wait is unbounded, not an error."""
    return pto * 2.0**expiries if expiries < 1024 else float("inf")


def pto_ms(rtt):
    """RFC 9002 §6.2.1's PTO from (smoothed_rtt, rttvar, the max_ack_delay it adds: the peer's once the handshake
    is confirmed, 0 before)."""
    return rtt[0] + max(4 * rtt[1], 1.0) + rtt[2]


def unacked(packets, acked):
    """Whether any data unit sent in packets is covered by no acknowledged packet's copy of it."""
    covered = collections.defaultdict(list)
    for pn, units in packets.items():
        if pn in acked:
            for key, lo, hi in units:
                covered[key].append((lo, hi))
    for pn, units in packets.items():
        if pn in acked:
            continue
        for key, lo, hi in units:
            if not any(a <= lo and hi <= b for a, b in merged(covered[key])):
                return True
    return False


def merged(ranges):
    out = []
    for lo, hi in sorted(ranges):
        if out and lo <= out[-1][1]:
            out[-1] = (out[-1][0], max(out[-1][1], hi))
        else:
            out.append((lo, hi))
    return out


def peer_connections(log_txt):
    """The stock quiche client's connections in the order it started them, from its log: each one's local port, whether
    it sent a CLOSE frame and whether it logged "connection closed" (its draining period over)."""
    out, by_scid = [], {}
    if os.path.exists(log_txt):
        with open(log_txt, errors="replace") as f:
            for line in f:
                m = QUICHE_CLIENT_CONNECTING.search(line)
                if m:
                    by_scid[m.group(2)] = {"port": int(m.group(1)), "close_sent": False, "closed": False}
                    out.append(by_scid[m.group(2)])
                    continue
                m = QUICHE_CLIENT_CLOSE_SENT.search(line)
                if m and m.group(1) in by_scid:
                    by_scid[m.group(1)]["close_sent"] = True
                m = QUICHE_CLIENT_CLOSED.search(line)
                if m:
                    port = int(m.group(1))
                    for c in reversed(out):
                        if c["port"] == port:
                            c["closed"] = True
                            break
    return out


def requests_served(output_txt):
    """[{"path", "session"}] our server printed for each request (REQUEST session=<qlog id> path=/<file>), once each."""
    seen = []
    if os.path.exists(output_txt):
        with open(output_txt, errors="replace") as f:
            for line in f:
                m = OUR_SERVER_REQUEST.search(line)
                if m and {"path": m.group(2).lstrip("/"), "session": m.group(1)} not in seen:
                    seen.append({"path": m.group(2).lstrip("/"), "session": m.group(1)})
    return seen


def peer_gave_up_by_port(log_txt):
    """{client port: requests the stock quiche client gave up on after its idle timeout} from its log, which names
    the connection's local port in the line before."""
    out = collections.Counter()
    port = None
    if os.path.exists(log_txt):
        with open(log_txt, errors="replace") as f:
            for line in f:
                m = QUICHE_CLIENT_CLOSED.search(line)
                if m:
                    port = int(m.group(1))
                m = PEER_IDLE_TIMEOUT.search(line)
                if m and port is not None:
                    out[port] += int(m.group(2)) - int(m.group(1))
    return out


def peer_handshake_timeouts(peer_dir):
    """{connection id, lowercase hex: packets the client received on it} for each connection whose handshake timer
    expired in the lsquic client's logs in its directory, which name each connection by its source connection id and
    report the packets it received when the connection is destroyed."""
    expired, received = set(), {}
    if os.path.isdir(peer_dir):
        for name in sorted(os.listdir(peer_dir)):
            if not (name.endswith(".out") or name == "log.txt"):
                continue
            with open(os.path.join(peer_dir, name), errors="replace") as f:
                for line in f:
                    m = LSQUIC_HANDSHAKE_TIMEOUT.search(line)
                    if m:
                        expired.add(m.group(1).lower())
                    m = LSQUIC_RECEIVED.search(line)
                    if m:
                        received[m.group(1).lower()] = int(m.group(2))
    return {cid: received[cid] for cid in expired if cid in received}


def peer_idle_timeouts(log_txt, output_txt):
    """How many requests the peer's own report says it gave up on after its idle timeout: the stock quiche client
    counts them in its log, the s2n-quic client names each one in the runner's output."""
    unanswered = 0
    if os.path.exists(log_txt):
        with open(log_txt, errors="replace") as f:
            for line in f:
                m = PEER_IDLE_TIMEOUT.search(line)
                if m:
                    unanswered += int(m.group(2)) - int(m.group(1))
    if os.path.exists(output_txt):
        with open(output_txt, errors="replace") as f:
            unanswered += sum(1 for line in f if PEER_IDLE_REQUEST_FAILED.search(line))
    return unanswered


def quiche_client_requests(log_txt):
    """The length of each request line the stock quiche client's log says it wrote, in the order of its streams."""
    if not os.path.exists(log_txt):
        return []
    with open(log_txt, errors="replace") as f:
        return [len(m.group(1)) + 2 for m in (QUICHE_CLIENT_REQUEST.search(line) for line in f) if m]


def attach_unfinished_requests(connections, lines):
    """For each request stream of a run's one connection that the peer never finished, the bytes of it we hold and the
    length of the request line the peer's own log says it wrote there. The stock quiche client writes its n-th request
    on its n-th stream; that is taken from its log only where the log names one request per stream it opened and every
    request that did arrive whole is as long as its line."""
    for c in connections:
        whole, unfinished = c.pop("_request_sizes"), c.pop("_unfinished_requests")
        if len(connections) != 1 or not lines or len(lines) != c["peer_bidi_streams_opened"]:
            continue
        if all(size == lines[s // 4] for s, size in whole.items()):
            c["peer_unfinished_requests"] = [
                {"stream_id": s, "bytes": held, "line": lines[s // 4]} for s, held in sorted(unfinished.items())
            ]


def gave_up_by_session(output_txt):
    """{our server's session id: requests the peer reports giving up on}: the s2n-quic client names each failed request's
    path, and our server names each request's path with its connection's session id."""
    session_of, failed = {}, []
    if os.path.exists(output_txt):
        with open(output_txt, errors="replace") as f:
            for line in f:
                m = OUR_SERVER_REQUEST.search(line)
                if m:
                    session_of[m.group(2)] = m.group(1)
                m = PEER_FAILED_REQUEST_PATH.search(line)
                if m:
                    failed.append(m.group(1))
    return collections.Counter(session_of[path] for path in failed if path in session_of)


def peer_recv_failures(log_txt):
    """[{"error"}] of each packet the stock quiche server's own log says it failed to process ("recv failed: <error>"),
    in order: quiche closes the connection with PROTOCOL_VIOLATION for any such error."""
    out = []
    if os.path.exists(log_txt):
        with open(log_txt, errors="replace") as f:
            out = [{"error": m.group(1)} for line in f for m in [QUICHE_SERVER_RECV_FAILED.search(line)] if m]
    return out


def peer_relinked_paths(log_txt):
    """[{"path", "from_seq", "to_seq"}] of each path the stock quiche server's own log says it gave another of our connection ids
    when we retired the one it had ("path ID 0 changed DCID: old seq num 0 new seq num 8"), in order. Its left paths are given one too."""
    out = []
    if os.path.exists(log_txt):
        with open(log_txt, errors="replace") as f:
            for line in f:
                m = QUICHE_PATH_RELINKED.search(line)
                if m:
                    out.append({"path": int(m.group(1)), "from_seq": int(m.group(2)), "to_seq": int(m.group(3))})
    return out


def peer_idle_limits(peer_qlog_dir):
    """{UDP port of the connection: ms} for each connection in the peer's qlogs that it closed on its idle or handshake timer:
    the time from the last event that restarted its idle timer to the close (RFC 9000 §10.1: a packet it processed, or its first
    ack-eliciting send since its last receipt). The port is either end the qlog names (the peer's own, or ours)."""
    limits = {}
    qlogs = sorted(f for f in os.listdir(peer_qlog_dir) if f.endswith(".sqlog")) if os.path.isdir(peer_qlog_dir) else []
    for name in qlogs:
        ports, restart, sent_since, closed = [], None, False, None
        for r in qlog_records(os.path.join(peer_qlog_dir, name)):
            kind, data, at = r.get("name", ""), r.get("data") or {}, r.get("time")
            if not isinstance(at, (int, float)):
                continue
            if kind.endswith("connection_started"):
                ports = [end[family]["port"] for end in (data.get("local") or {}, data.get("remote") or {}) for family in end if isinstance(end[family], dict) and "port" in end[family]]
            elif kind.endswith("packet_received"):
                restart, sent_since = float(at), False
            elif kind.endswith("packet_sent") and not sent_since and any(f.get("frame_type") not in NOT_ACK_ELICITING for f in data.get("frames") or []):
                restart, sent_since = float(at), True
            elif kind.endswith("connection_closed") and data.get("trigger") in PEER_CLOSE_TRIGGERS:
                closed = float(at)
        if closed is not None and restart is not None:
            for port in ports:
                limits[port] = round(closed - restart, 3)
    return limits


def attach_peer_idle_limits(connections, peer_qlog_dir, peer):
    """Writes "peer_idle_timeout_ms" into each connection's wire record that has one to give (see the module's account)."""
    limits = peer_idle_limits(peer_qlog_dir)
    for c in connections:
        wire = c.get("wire")
        if wire is None:
            continue
        if wire["port"] in limits:
            wire["peer_idle_timeout_ms"] = limits[wire["port"]]
        elif peer in PEER_HANDSHAKE_IDLE_MS and "1RTT" not in (wire.get("key_windows") or {}):
            wire["peer_idle_timeout_ms"] = PEER_HANDSHAKE_IDLE_MS[peer]


def peer_sent_closes(peer_qlog_dir):
    """[{"code", "space"}] of each CONNECTION_CLOSE frame the peer's own qlog shows it sending, in order: a peer that
    ended a connection itself, whether or not the close reached us. [] without exactly one qlog of the peer's."""
    qlogs = sorted(f for f in os.listdir(peer_qlog_dir) if f.endswith(".sqlog")) if os.path.isdir(peer_qlog_dir) else []
    if len(qlogs) != 1:
        return []
    out = []
    for record in qlog_records(os.path.join(peer_qlog_dir, qlogs[0])):
        if not record.get("name", "").endswith("packet_sent"):
            continue
        for frame in (record.get("data") or {}).get("frames") or []:
            if frame.get("frame_type") == "connection_close":
                out.append({"code": int(frame.get("error_code", 0)), "space": frame.get("error_space", TRANSPORT_SPACE)})
    return out


def peer_backend_unanswered(log_txt):
    """[{"path", "backend_idle_ms"}] of each request the haproxy server's log shows its frontend reading (fe.clireq)
    and its backend closing (be.closed) with no response (be.srvrep), with how long its backend had been idle: from the
    close of the exchange before to this request, each timed by the trace line before it ("backend_idle_ms" is absent
    for the first request, or when no trace line times it)."""
    out, sessions = [], {}
    at = last_closed = None
    if os.path.exists(log_txt):
        with open(log_txt, errors="replace") as f:
            for line in f:
                m = HAPROXY_TRACE_TIME.match(line)
                if m:
                    at = datetime.datetime.fromisoformat(m.group(1))
                    continue
                m = HAPROXY_SESSION_EVENT.match(line)
                if not m:
                    continue
                session, event, path = m.groups()
                if event == "fe.clireq" and path:
                    request = {"path": path}
                    if at is not None and last_closed is not None:
                        request["backend_idle_ms"] = round((at - last_closed).total_seconds() * 1000, 3)
                    sessions[session] = request
                elif event == "be.srvrep":
                    sessions.pop(session, None)
                elif event == "be.closed":
                    last_closed = at
                    if session in sessions:
                        out.append(sessions.pop(session))
    return out


def attribute_by_request_path(connections, by_session):
    """A connection whose session the peer's report names gave up on that many requests."""
    for c in connections:
        for session, count in by_session.items():
            if session in c["qlog"]:
                c["peer_gave_up_requests"] = c.get("peer_gave_up_requests", 0) + count


def resumed_client_losses(output_txt):
    """[{connection, lost_stream_before_first_ack}] for each connection the neqo client logged "Enabled 0-RTT" on:
    how many of its own STREAM tokens it declared lost before the first ACK it received in the application space."""
    resumed, acked, lost = [], set(), collections.Counter()
    if os.path.exists(output_txt):
        with open(output_txt, errors="replace") as f:
            for line in f:
                m = NEQO_CLIENT_EVENT.search(line)
                if not m:
                    continue
                cid, event = m.groups()
                if event == "Enabled 0-RTT":
                    resumed.append(cid)
                elif event.startswith("Rx ACK"):
                    acked.add(cid)
                elif cid not in acked:
                    lost[cid] += 1
    return [{"connection": cid, "lost_stream_before_first_ack": lost[cid]} for cid in resumed]


def peer_log_lines_matching(test_dir, side, pattern):
    """How many lines of the peer's whole container log (<peer dir>/container.log, which the patched runner reads from Docker
    after `up` returned) match; None when there is no such file. output.txt's copy of the peer's output is the stream
    `up --abort-on-container-exit` printed, which lacks what the peer wrote in the last milliseconds before our endpoint exited."""
    path = os.path.join(test_dir, "server" if side == "client" else "client", "container.log")
    if not os.path.exists(path):
        return None
    with open(path, errors="replace") as f:
        return sum(1 for line in f if pattern.search(line))


def runner_output(output_txt, side):
    """(container exits, our client's migration summaries, runner verdicts, simulator deliveries to us, to the
    peer and from the peer, the peer's datagrams a drop list dropped)."""
    exits, migrations, runner, to_us, to_peer, from_peer = {}, [], {}, {}, {}, {}
    droplist_from_peer = 0
    if os.path.exists(output_txt):
        with open(output_txt, errors="replace") as f:
            for line in f:
                m = HANDSHAKES.search(line)
                if m:
                    runner["handshakes"] = {"expected": int(m.group(1)), "got": int(m.group(2))}
                m = TIME_LIMIT.search(line)
                if m:
                    runner["time_limit_s"] = int(m.group(1))
                if NO_PATH_CHALLENGE.search(line):
                    runner["server_first_packets_without_path_challenge"] = (
                        runner.get("server_first_packets_without_path_challenge", 0) + 1
                    )
                m = UNANSWERED_PATH_CHALLENGE.search(line)
                if m:
                    data = sorted({challenge_data(c) for c in m.group(1).split(",") if c.strip()})
                    runner["unanswered_path_challenges"] = len(data)
                    runner["unanswered_path_challenge_data"] = data
                m = SCENARIO_LINE.search(line)
                if m:
                    runner["scenario"] = m.group(1)
                if WRONG_CONTENT.search(line):
                    runner["wrong_content_downloads"] = runner.get("wrong_content_downloads", 0) + 1
                if DOWNLOADS_VERIFIED.search(line):
                    runner["download_checks_passed"] = runner.get("download_checks_passed", 0) + 1
                if DOWNLOAD_CHECK_FAILED.search(line):
                    runner["download_checks_failed"] = runner.get("download_checks_failed", 0) + 1
                m = SHORT_DOWNLOAD.search(line)
                if m and 0 < int(m.group(3)) < int(m.group(2)):
                    runner.setdefault("short_downloads", []).append(
                        {"file": m.group(1), "expected": int(m.group(2)), "downloaded": int(m.group(3))}
                    )
                if ONE_RTT_OVERRUN.search(line):
                    runner["one_rtt_overrun"] = True
                if EMPTY_DOWNLOAD.search(line):
                    runner["empty_downloads"] = runner.get("empty_downloads", 0) + 1
                m = EMPTY_DOWNLOAD_FILE.search(line)
                if m:
                    runner.setdefault("empty_download_files", []).append(m.group(1))
                # The simulator's rebinding tests: each move of the client's address, and each datagram it dropped
                # because the address it was sent to no longer exists (a NAT forgetting the old binding).
                for _ in SIM_REBINDING.finditer(line):
                    runner["sim_rebindings"] = runner.get("sim_rebindings", 0) + 1
                dropped = len(SIM_UNKNOWN_BINDING.findall(line))
                if dropped:
                    runner["sim_old_binding_drops"] = runner.get("sim_old_binding_drops", 0) + dropped
                if NGINX_NO_CLIENT_ID.search(line):
                    runner["peer_no_client_id_for_new_path"] = runner.get("peer_no_client_id_for_new_path", 0) + 1
                m = MISSING_FILES.search(line)
                if m:
                    runner["missing_downloads"] = runner.get("missing_downloads", 0) + len(re.findall(r"'[^']*'", m.group(1)))
                droplist_from_peer += SIM_DROPLIST.findall(line).count(PEER_ADDRESS[side])
                for action, source, address, port in SIM_DATAGRAM.findall(line):
                    ours = address == OUR_ADDRESS[side]
                    counted = [(to_us if ours else to_peer, int(port))]
                    if ours:
                        counted.append((from_peer, int(source)))
                    for toward, key in counted:
                        seen = toward.setdefault(key, {"port": key, "datagrams": 0, "delivered": 0})
                        seen["datagrams"] += 1
                        seen["delivered"] += action == "Forwarding"
                m = EXIT_LINE.search(line)
                if m:
                    exits[m.group(1)] = int(m.group(2))
                m = MIGRATION_SUMMARY.search(line)
                if m:
                    summary = {"attempted": int(m.group(1)), "succeeded": int(m.group(2))}
                    if m.group(3):
                        summary["first_unmoved"] = m.group(3)
                    migrations.append(summary)
    by_port = lambda seen: sorted(seen.values(), key=lambda d: d["port"])
    return exits, migrations, runner, by_port(to_us), by_port(to_peer), by_port(from_peer), droplist_from_peer


def challenge_data(text):
    """A PATH_CHALLENGE/PATH_RESPONSE's 8 bytes as plain lowercase hex, from the runner's 'e4:ba:...' or tshark's
    field output with or without separators."""
    return re.sub(r"[^0-9a-f]", "", text.strip().strip("'\"").lower())


CONNECTION_CLOSE_FRAMES = (0x1C, 0x1D)  # RFC 9000 §19.19


def path_frames_of(capture, keylog):
    """[(source address, "challenge" | "response" | "close", data, source port)] in capture order, of every PATH_CHALLENGE,
    PATH_RESPONSE and CONNECTION_CLOSE (no data) tshark decrypts in [capture] with [keylog]; None when tshark is
    absent or fails."""
    tshark = shutil.which("tshark")
    if tshark is None:
        return None
    try:
        done = subprocess.run(
            [tshark, "-n", "-r", capture, "-o", f"tls.keylog_file:{keylog}", "-d", "udp.port==443,quic",
             "-Y", "quic.path_challenge.data || quic.path_response.data || quic.frame_type == 0x1c || quic.frame_type == 0x1d",
             "-T", "fields", "-E", "separator=/t", "-E", "aggregator=,",
             "-e", "ip.src", "-e", "quic.path_challenge.data", "-e", "quic.path_response.data", "-e", "quic.frame_type",
             "-e", "udp.srcport"],
            capture_output=True, text=True, timeout=600, check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    if done.returncode != 0:
        return None
    frames = []
    for line in done.stdout.splitlines():
        fields = line.split("\t")
        if len(fields) < 5:
            continue
        port = int(fields[4])
        for kind, values in (("challenge", fields[1]), ("response", fields[2])):
            frames += [(fields[0], kind, challenge_data(v), port) for v in values.split(",") if v.strip()]
        if any(int(v, 0) in CONNECTION_CLOSE_FRAMES for v in fields[3].split(",") if v.strip()):
            frames.append((fields[0], "close", "", port))
    return frames


def decrypted_path_frames(test_dir, side):
    """[path_frames_of] our side of the link and the peer's; None without both captures, a key log, or tshark."""
    keylog = next((k for k in (os.path.join(test_dir, r, "keys.log") for r in ("client", "server")) if os.path.exists(k)), None)
    ours = os.path.join(test_dir, "sim", CAPTURE[side])
    theirs = os.path.join(test_dir, "sim", CAPTURE["server" if side == "client" else "client"])
    if keylog is None or not (os.path.exists(ours) and os.path.exists(theirs)):
        return None
    on_ours, on_theirs = path_frames_of(ours, keylog), path_frames_of(theirs, keylog)
    return None if on_ours is None or on_theirs is None else (on_ours, on_theirs)


def wire_path_frames(on_ours, on_theirs, side):
    """The PATH_CHALLENGE data the peer sent on its side of the link, the challenges of its that reached our side,
    those of them that were there before our CONNECTION_CLOSE left and got no response, and the PATH_RESPONSE data we
    sent."""
    responses = {d for src, kind, d, _ in on_ours if kind == "response" and src == OUR_ADDRESS[side]}
    closed_at = next((i for i, (src, kind, _, _) in enumerate(on_ours) if kind == "close" and src == OUR_ADDRESS[side]), len(on_ours))
    # On its own side of the link the peer's address is its own; on ours, everything not from us is the peer's
    # (the simulator rewrites the rebinding endpoint's address on the far side).
    return {
        "peer_sent_challenges": sorted({d for src, kind, d, _ in on_theirs if kind == "challenge" and src == PEER_ADDRESS[side]}),
        "challenges_reached_us": sorted({d for src, kind, d, _ in on_ours if kind == "challenge" and src != OUR_ADDRESS[side]}),
        "open_and_unanswered": sorted(
            {d for src, kind, d, _ in on_ours[:closed_at] if kind == "challenge" and src != OUR_ADDRESS[side]} - responses
        ),
        "our_responses": sorted(responses),
    }


def client_moves(test_dir, connections, frames):
    """[{"move", "result", "path_challenges_tx"}] of each move our migrating client made, in order: the typed result it printed,
    and for a move that was not carried how many PATH_CHALLENGEs of ours left on a port of its own, read from our side of the link
    ([frames], None when it could not be decrypted: the count is then absent). A move that is carried names its port; the ports
    that probed between two of those belong to the moves between them that were not carried and were not refused before a probe."""
    printed = []
    for log in (os.path.join(test_dir, "output.txt"), os.path.join(test_dir, "client", "container.log")):
        if os.path.exists(log):
            with open(log, errors="replace") as f:
                printed.append(MIGRATION_MOVE.findall(f.read()))
    # The container's own log is whole; the stream in output.txt can have lost its last lines.
    lines = max(printed, key=len, default=[])
    moves = [{"move": int(number), "result": result} for number, result, _ in lines]
    if frames is None:
        return moves
    probed = collections.Counter(port for src, kind, _, port in frames if kind == "challenge" and src == OUR_ADDRESS["client"])
    for c in connections:
        probed.pop(c.get("wire", {}).get("port"), None)
    ports, carried = list(probed), {int(port) for _, _, port in lines if port}
    for move, (_, result, port) in zip(moves, lines):
        if result == MOVED:
            if int(port) in ports:
                ports = ports[ports.index(int(port)) + 1 :]
        elif result not in REFUSED_BEFORE_A_PROBE:
            own = ports.pop(0) if ports and ports[0] not in carried else None
            move["path_challenges_tx"] = probed[own]
    return moves


def peer_new_destinations(captures, side, tokens):
    """[{"to", "first_delivered", "datagrams", "last_to", "peer_bytes", "our_bytes"}] of each address the peer server
    sent to after its first, in the order it first did, read from the server-side capture: whether that first datagram
    (at a rebinding or our move, the peer's PATH_CHALLENGE) reached us unchanged, how many datagrams the peer sent
    there, whether the peer's last datagram went there, the bytes it sent there and received from there before its
    first stateless reset bearing one of [tokens], and "reset_after_s" (seconds from the first datagram to that address
    until the reset, present only when the peer reset). [] for a peer client."""
    if side != "client":
        return []
    theirs = PEER_ADDRESS[side]
    reached = collections.Counter(d[5] for d in captures["client"] if d[1] == theirs)
    sent = [d for d in captures["server"] if d[1] == theirs]
    reset_at = next((d[0] for d in sent if reset_token_of(d[5], tokens) is not None), float("inf"))
    order, first, count, first_at = [], {}, collections.Counter(), {}
    peer_bytes, our_bytes = collections.Counter(), collections.Counter()
    for d in captures["server"]:
        if d[0] >= reset_at:
            break
        if d[1] == theirs:
            peer_bytes[f"{d[3]}:{d[4]}"] += len(d[5])
        elif d[3] == theirs:
            our_bytes[f"{d[1]}:{d[2]}"] += len(d[5])
    for d in sent:
        to = f"{d[3]}:{d[4]}"
        if to not in first:
            order.append(to)
            first[to] = d[5]
            first_at[to] = d[0]
        count[to] += 1
    last_to = f"{sent[-1][3]}:{sent[-1][4]}" if sent else ""
    return [
        {
            "to": to,
            "first_delivered": reached[first[to]] > 0,
            "datagrams": count[to],
            "last_to": to == last_to,
            "peer_bytes": peer_bytes[to],
            "our_bytes": our_bytes[to],
            # Seconds from the peer's first datagram to this address until its first stateless reset; absent without a reset.
            **({"reset_after_s": round((reset_at - first_at[to]) / 1000, 3)} if reset_at != float("inf") else {}),
        }
        for to in order[1:]
    ]


def addresses_on_our_side(captures, side):
    """([address:port of each source the peer's datagrams reached our side of the link from], [address:port of each
    destination of our datagrams]), each in the order first seen: a peer client whose address changed shows more than
    one source, and where our server answered shows in the second list. Both lists are empty without our capture."""
    ours = OUR_ADDRESS[side]
    sources, destinations = [], []
    for _, source, source_port, destination, destination_port, _ in captures[side]:
        key, seen = (f"{destination}:{destination_port}", destinations) if source == ours else (f"{source}:{source_port}", sources)
        if key not in seen:
            seen.append(key)
    return sources, destinations


def peer_reset_tokens(records):
    """{token: sequence number of the peer's id it came with} of every stateless reset token the peer gave this
    connection: its transport parameters' (id 0) and each NEW_CONNECTION_ID frame's."""
    tokens = {}
    for r in records:
        data = r.get("data") or {}
        name = r.get("name", "")
        if name.endswith("parameters_set") and data.get("initiator") == "remote" and data.get("stateless_reset_token"):
            tokens[bytes.fromhex(data["stateless_reset_token"])] = 0
        elif name.endswith("packet_received"):
            for f in data.get("frames") or []:
                if f.get("frame_type") == "new_connection_id" and f.get("stateless_reset_token"):
                    tokens[bytes.fromhex(f["stateless_reset_token"])] = int(f.get("sequence_number", 0))
    return tokens


def reset_token_of(payload, tokens):
    """The token [payload] ends in when it is a stateless reset bearing one of [tokens] (a short header, at least 21
    bytes), else None."""
    if len(payload) < SMALLEST_STATELESS_RESET or payload[0] & LONG_HEADER:
        return None
    tail = payload[-RESET_TOKEN_LENGTH:]
    return tail if tail in tokens else None


def peer_stateless_resets(records, side, captures):
    """{"datagrams", "id_seqs"} of the peer's datagrams on our side of the link that are stateless resets bearing a
    token it gave this connection; None when there is no capture of our side."""
    if not captures[side]:
        return None
    tokens = peer_reset_tokens(records)
    seqs = [tokens[t] for d in captures[side] if d[1] == PEER_ADDRESS[side] and (t := reset_token_of(d[5], tokens)) is not None]
    return {"datagrams": len(seqs), "id_seqs": sorted(set(seqs))}


def timer_and_wire(path, side, captures, gave_up, handshake_timeouts, peer_connections=()):
    """connection_facts plus what our retransmission timer did after our last receipt, the peer's handshake timeouts
    on the connection ids we addressed it by and, when the captures show the connection's 4-tuple, its wire record
    and the peer's report on it."""
    facts = connection_facts(path, side)
    records = list(qlog_records(path))
    facts["probes_missing_a_space"], facts["late_probes"], facts["late_probe_windows"] = probe_detail(records, side)
    facts["peer_handshake_timeouts"] = [
        {"received": handshake_timeouts[i.hex()]} for i in sorted(peer_connection_ids(records)) if i.hex() in handshake_timeouts
    ]
    resets = peer_stateless_resets(records, side, captures)
    if resets is not None:
        facts["peer_stateless_resets"] = resets
    wire = wire_facts(records, side, facts, captures)
    if wire is not None:
        facts["wire"] = wire
        facts["peer_gave_up_requests"] = gave_up[wire["port"]]
        theirs = [p for p in peer_connections if p["port"] == wire["port"]]
        if theirs:
            facts["peer_finished_connection"] = theirs[-1]["closed"] and gave_up[wire["port"]] == 0
    return facts


ANSI_STYLE = re.compile(r"\x1b\[[0-9;]*m")
S2N_CONNECTION_LINE = re.compile(r"s2n_quic:client:conn: (.*) id=(\d+)\s*$")
S2N_REMOTE_ID = re.compile(r"remote_cid: 0x([0-9a-f]+)")


def s2n_idled_out_ids(logs_txt):
    """Every connection id of ours that the s2n-quic client's own log shows on a connection it closed for its idle timeout."""
    ids, idled = collections.defaultdict(set), set()
    if os.path.exists(logs_txt):
        with open(logs_txt, errors="replace") as f:
            for line in f:
                m = S2N_CONNECTION_LINE.search(ANSI_STYLE.sub("", line))
                if not m:
                    continue
                event, connection = m.groups()
                ids[connection].update(S2N_REMOTE_ID.findall(event))
                if event.startswith("connection_closed: error=IdleTimerExpired"):
                    idled.add(connection)
    return set().union(*(ids[connection] for connection in idled))


def attribute_by_connection_id(connections, idled_out):
    """A connection of our server that never received a request and whose id the peer's log names among those it idled out on is one
    it gave up on. The client ends at its first failure, so others may be as stuck at that moment, and a count cannot tell them apart."""
    for c in connections:
        if "wire" in c and c["wire"]["scid"] in idled_out and "first_request_ms" not in c:
            c["peer_gave_up_requests"] = 1


def attribute_by_elimination(connections, side, gave_up, unanswered):
    """A peer whose report names no port (s2n-quic names request paths) gave up on unanswered requests; when exactly
    that many connections of our server never received a request (one request per connection), those are the ones."""
    if side != "server" or gave_up or not unanswered:
        return
    never = [c for c in connections if "wire" in c and "first_request_ms" not in c]
    if len(never) == unanswered:
        for c in never:
            c["peer_gave_up_requests"] = 1


def gap_sends(peer_qlog, gaps, rx_pns, acked_by_us):
    """What the peer's own qlog shows about each byte range [gaps] ((stream id, start, end), from our receipts) it never
    delivered: how many of its packets carried any of those bytes, how many of those packets we received or
    acknowledged (none, or the bytes would not be missing), whether it sent a PATH_CHALLENGE after its first such packet
    (it had seen our address change) and how many packets numbered above that challenge carried the bytes again. A peer
    that lost the data with a packet to an address we had left and never sent it again leaves the last at 0."""
    sends, challenges = {}, []
    for record in qlog_records(peer_qlog):
        data = record.get("data") or {}
        header = data.get("header") or {}
        if not record.get("name", "").endswith("packet_sent") or header.get("packet_type") not in APPLICATION_SPACES:
            continue
        number = header.get("packet_number")
        if number is None:
            continue
        for frame in data.get("frames") or []:
            if frame.get("frame_type") == "path_challenge":
                challenges.append(int(number))
            elif frame.get("frame_type") == "stream":
                start = int(frame.get("offset", 0))
                end = start + int(frame.get("length", (frame.get("raw") or {}).get("payload_length", 0)))
                sends.setdefault(int(frame.get("stream_id", 0)), []).append((int(number), start, end))
    out = []
    for stream_id, lo, hi in gaps:
        carrying = sorted({n for n, start, end in sends.get(stream_id, []) if start < hi and lo < end})
        challenge = min((c for c in challenges if carrying and c > carrying[0]), default=None)
        out.append({
            "stream_id": stream_id,
            "range": [lo, hi],
            "peer_sends": len(carrying),
            "peer_sends_we_received_or_acked": len([n for n in carrying if n in rx_pns or n in acked_by_us]),
            "challenge_after_first_send": challenge is not None,
            "peer_sends_after_that_challenge": len([n for n in carrying if challenge is not None and n > challenge]),
        })
    return out


def attach_gap_sends(connections, peer_qlog_dir):
    """Replaces each connection's "rx_stream_gaps" by [gap_sends] when the peer left a qlog of the one connection;
    drops the private "_" facts either way."""
    peer_qlogs = sorted(f for f in os.listdir(peer_qlog_dir) if f.endswith(".sqlog")) if os.path.isdir(peer_qlog_dir) else []
    for c in connections:
        gaps, rx_pns, acked_by_us = c.pop("_gaps", []), c.pop("_rx_pns", set()), c.pop("_acked_by_us", set())
        if gaps and len(connections) == 1 and len(peer_qlogs) == 1:
            c["rx_stream_gaps"] = gap_sends(os.path.join(peer_qlog_dir, peer_qlogs[0]), gaps, rx_pns, acked_by_us)


def evidence(logs, direction, peer):
    side = our_side(direction)
    pair = f"ditchoom_{peer}" if side == "server" else f"{peer}_ditchoom"
    root = os.path.join(logs, pair)
    tests = {}
    if not os.path.isdir(root):
        return tests
    for test in sorted(os.listdir(root)):
        test_dir = os.path.join(root, test)
        if not os.path.isdir(test_dir):
            continue
        qlog_dir = os.path.join(test_dir, side, "qlog")
        qlogs = sorted(f for f in os.listdir(qlog_dir) if f.endswith(".sqlog")) if os.path.isdir(qlog_dir) else []
        exits, migrations, runner, to_us, to_peer, from_peer, droplist_from_peer = runner_output(
            os.path.join(test_dir, "output.txt"), side
        )
        captures = {s: read_capture(os.path.join(test_dir, "sim", CAPTURE[s])) for s in CAPTURE}
        gave_up = peer_gave_up_by_port(os.path.join(test_dir, "client", "log.txt")) if side == "server" else collections.Counter()
        handshake_timeouts = peer_handshake_timeouts(os.path.join(test_dir, "client" if side == "server" else "server"))
        theirs = peer_connections(os.path.join(test_dir, "client", "log.txt")) if side == "server" else []
        connections = [timer_and_wire(os.path.join(qlog_dir, q), side, captures, gave_up, handshake_timeouts, theirs) for q in qlogs]
        attach_unfinished_requests(
            connections, quiche_client_requests(os.path.join(test_dir, "client", "log.txt")) if side == "server" else []
        )
        attach_gap_sends(connections, os.path.join(test_dir, "server" if side == "client" else "client", "qlog"))
        attach_peer_idle_limits(connections, os.path.join(test_dir, "server" if side == "client" else "client", "qlog"), peer)
        tokens = {t: s for q in qlogs for t, s in peer_reset_tokens(qlog_records(os.path.join(qlog_dir, q))).items()}
        unanswered = peer_idle_timeouts(
            os.path.join(test_dir, "client" if side == "server" else "server", "log.txt"), os.path.join(test_dir, "output.txt")
        )
        if side == "server":
            attribute_by_request_path(connections, gave_up_by_session(os.path.join(test_dir, "output.txt")))
            attribute_by_connection_id(connections, s2n_idled_out_ids(os.path.join(test_dir, "client", "logs.txt")))
        if not any(c.get("peer_gave_up_requests") for c in connections):
            attribute_by_elimination(connections, side, gave_up, unanswered)
        peer_no_client_id = peer_log_lines_matching(test_dir, side, NGINX_NO_CLIENT_ID)
        if peer_no_client_id:
            # The container's own log is whole; the stream in output.txt can have lost its last lines, so the larger count is the true one.
            runner["peer_no_client_id_for_new_path"] = max(runner.get("peer_no_client_id_for_new_path", 0), peer_no_client_id)
        tests[test] = {
            "connections": connections,
            "exits": exits,
            "migrations": migrations,
            "runner": runner,
            "sim_to_us": to_us,
            "sim_to_peer": to_peer,
            "sim_from_peer": from_peer,
            "sim_droplist_from_peer": droplist_from_peer,
            "peer_unanswered_requests": unanswered,
            "peer_connections": theirs,
            "requests_served": requests_served(os.path.join(test_dir, "output.txt")) if side == "server" else [],
            "peer_new_destinations": peer_new_destinations(captures, side, tokens),
            "peer_backend_unanswered": peer_backend_unanswered(os.path.join(test_dir, "server", "log.txt")) if side == "client" else [],
            "peer_recv_failures": peer_recv_failures(os.path.join(test_dir, "server", "log.txt")) if side == "client" else [],
            "peer_relinked_paths": peer_relinked_paths(os.path.join(test_dir, "server", "log.txt")) if side == "client" else [],
            "peer_sent_closes": peer_sent_closes(os.path.join(test_dir, "server", "qlog")) if side == "client" else [],
        }
        if side == "server":
            tests[test]["peer_source_addresses"], tests[test]["our_destinations"] = addresses_on_our_side(captures, side)
        if runner.get("scenario") in RANDOM_SCENARIOS:
            # The scenario drops or corrupts datagrams at random, so what the link did is not a fixed schedule: the
            # ledger records it, datagram by datagram, for quic-interop-verdict.py.
            built = ledger_module().build(test_dir, side, sys.modules[__name__])
            tests[test]["ledger"] = {"missing": built.reason} if isinstance(built, ledger_module().Missing) else built
        frames = decrypted_path_frames(test_dir, side)
        if frames is not None:
            tests[test]["wire_path_frames"] = wire_path_frames(*frames, side)
        if side == "client":
            tests[test]["moves"] = client_moves(test_dir, connections, None if frames is None else frames[0])
        resumed = resumed_client_losses(os.path.join(test_dir, "output.txt")) if side == "server" else []
        if resumed:
            tests[test]["peer_resumed_connections"] = resumed
    return tests


def main(argv):
    if len(argv) not in (5, 6):
        print(__doc__, file=sys.stderr)
        return 2
    logs, direction, peer, out = argv[1:5]
    tests = evidence(logs, direction, peer)
    if len(argv) == 6:
        for test, retry in evidence(argv[5], direction, peer).items():
            if test in tests:
                tests[test]["retry"] = retry
    with open(out, "w") as f:
        json.dump({"direction": direction, "peer": peer, "tests": tests}, f, indent=1, sort_keys=True)
        f.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

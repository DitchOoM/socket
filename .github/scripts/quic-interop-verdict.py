#!/usr/bin/env python3
"""The verdict on a failed test whose simulator scenario loses or corrupts datagrams at random (drop-rate, corrupt-rate).

The test runs on a simulated link whose two captures show every datagram each side sent and what the link did with it
(quic-interop-ledger.py reads them with the endpoints' TLS keys). So a failure is not judged by how likely it was:
the ledger says exactly which data reached its receiver and which never did, and our qlog says what our endpoint did
about it. The verdict is one of four named outcomes, no cell-specific knowledge and no peer names in any rule:

  OurFault(obligation, detail)         blocks. Our endpoint did not keep an obligation the ledger shows was owed:
                                       it crashed or exited abnormally, did not read an intact datagram, did not
                                       acknowledge an ack-eliciting packet that reached it, probed late (RFC 9002
                                       §6.2, PTO doubled per expiry) or without the data outstanding, answered no
                                       request, closed with an error, or delivered wrong content.
  ExplainedByLoss(facts)               does not block. Data the failure needed (see needed_items) was sent, never reached
                                       its receiver in any copy in time, and every obligation of ours above held to the end.
                                       A copy reaches its receiver in time when it arrives before the receiver's idle deadline
                                       (RFC 9000 §10.1: the effective idle timeout after the later of the last packet the receiver
                                       could read and its first ack-eliciting send after that, see idle_deadline); one that
                                       arrives later reached a connection already gone. Without the idle timeout in the evidence
                                       every delivered copy counts, as before.
  PeerFault(obligation, detail)        does not block, is reported. The peer did not acknowledge an ack-eliciting packet
                                       of ours that reached it intact while it kept sending in the same packet number space.
  Unexplained(reason)                  blocks. The evidence is missing or truncated, a packet could not be read, or
                                       nothing in the ledger accounts for the failure.

A test that failed only because the runner counted more handshakes than it expected (it counts the server's Initial source
ids) is judged by surplus_handshakes: ExplainedByLoss only when our client opened as many connections as expected and every
extra source id is a server's second answer to a client connection that had been answered before, with every datagram the
earlier id sent lost or corrupted. A server of ours that made two connections for one client is OurFault(one-connection-per-client).

A failure is never ExplainedByLoss because some packets were lost: the lost data has to be what the failure needed,
and have no delivered copy.
"""
import collections
from dataclasses import dataclass

RANDOM_SCENARIOS = ("drop-rate", "corrupt-rate")
# Exits that mean our process died on its own: SIGABRT, SIGBUS, SIGSEGV (128 + signal). 137 and 143 are the runner
# stopping a container; 0 and 1 are our endpoint's own success and "the transfer did not complete".
CRASH_EXITS = (134, 135, 139)
ORDINARY_EXITS = (0, 1, 137, 143)
# An ack-eliciting packet that reached its receiver is acknowledged within max_ack_delay (RFC 9000 §13.2.1, 25 ms by
# default, at most 2^14 ms); a packet unacknowledged this long after delivery, while the receiver kept sending in the
# same packet number space, was ignored.
ACK_SLACK_MS = 1000.0
ACK_ELICITING = ("crypto", "stream", "handshake_done", "ping", "other")
NOT_ESTABLISHED = "Failed to establish connection"


@dataclass(frozen=True)
class OurFault:
    obligation: str
    detail: str
    blocks = True


@dataclass(frozen=True)
class ExplainedByLoss:
    facts: str
    blocks = False


@dataclass(frozen=True)
class PeerFault:
    obligation: str
    detail: str
    blocks = False


@dataclass(frozen=True)
class Unexplained:
    reason: str
    blocks = True


def name_of(v):
    return type(v).__name__


def describe(v):
    if isinstance(v, (OurFault, PeerFault)):
        return f"{name_of(v)}({v.obligation}): {v.detail}"
    if isinstance(v, ExplainedByLoss):
        return f"ExplainedByLoss: {v.facts}"
    return f"Unexplained: {v.reason}"


def blocking(verdicts):
    return any(v.blocks for v in verdicts)


def merged(intervals):
    out = []
    for lo, hi in sorted(intervals):
        if out and lo <= out[-1][1]:
            out[-1][1] = max(out[-1][1], hi)
        else:
            out.append([lo, hi])
    return out


def uncovered(wanted, have):
    """The parts of the [lo, hi) intervals [wanted] that no interval of [have] covers."""
    have = merged(have)
    out = []
    for lo, hi in merged(wanted):
        at = lo
        for h_lo, h_hi in have:
            if h_hi <= at or h_lo >= hi:
                continue
            if h_lo > at:
                out.append((at, h_lo))
            at = max(at, h_hi)
        if at < hi:
            out.append((at, hi))
    return out


def space_of(packet):
    return "1RTT" if packet["space"] in ("0RTT", "1RTT") else packet["space"]


def data_items(datagram):
    """[(key, lo, hi)] of the data a datagram's packets carried: CRYPTO per packet number space, STREAM per stream id (a
    FIN as the one-byte mark at the stream's end), HANDSHAKE_DONE."""
    out = []
    for p in datagram["packets"]:
        for f in p["frames"] or []:
            if f[0] == "crypto":
                out.append((("crypto", space_of(p)), f[1], f[1] + f[2]))
            elif f[0] == "stream":
                out.append((("stream", f[1]), f[2], f[2] + f[3]))
                if f[4]:
                    out.append((("stream-fin", f[1]), f[2] + f[3], f[2] + f[3] + 1))
            elif f[0] == "handshake_done":
                out.append((("handshake_done",), 0, 1))
    return out


def needed_keys(c, ours):
    """Which data the failure could not do without. CRYPTO in the Initial and Handshake spaces, both ways, whatever
    either side believes: a peer that never got our Finished has not completed the handshake we think we have. And,
    once our endpoint holds the connection established, the streams, both ways (a request not delivered is not
    answered, a response not delivered is not finished), and a server's HANDSHAKE_DONE (a client may hold its requests
    for it). CRYPTO in the 1-RTT space (session tickets) is not needed."""
    established = c is not None and c.get("close_reason") != NOT_ESTABLISHED

    def needed(key, sender):
        if key in (("crypto", "initial"), ("crypto", "handshake")):
            return True
        if not established:
            return False
        return key[0] in ("stream", "stream-fin") or (key == ("handshake_done",) and sender == "us" and ours == "server")

    return needed


def readable_by_peer(ledger):
    """readable(packet space, arrival ms) for the peer, from what the ledger shows reached it, not from an assumption (an
    over-estimate of its keys, so its deadline is never early): Handshake and 0-RTT packets after one of our Initial
    packets with CRYPTO reached it (the ClientHello or ServerHello), 1-RTT packets after one of our Handshake packets
    with CRYPTO did (its Finished; before it a 1-RTT packet is unreadable, RFC 9001 §5.7)."""
    def first_arrival(space):
        times = [d["arrived"] for d in ledger if d["from"] == "us" and d["fate"] == "delivered" and d.get("arrived") is not None
                 and any(p["space"] == space and any(f[0] == "crypto" for f in p["frames"] or []) for p in d["packets"])]
        return min(times, default=float("inf"))
    since = {"initial": float("-inf"), "handshake": first_arrival("initial"), "0RTT": first_arrival("initial"),
             "1RTT": first_arrival("handshake")}
    return lambda space, at: at >= since.get(space, float("inf"))


def idle_deadline(ledger, receiver, idle, readable):
    """The ms (ledger time) after which [receiver] ("us" or "peer") had timed out, or None when no packet could keep it alive
    or [idle] is unknown. RFC 9000 §10.1: its timer restarts when it processes a packet, [readable(space, ms)], and when it
    sends an ack-eliciting packet and has sent none since its last receipt; it ends the connection [idle] ms later. Walks the
    events in time order and stops at the first that comes after the deadline the earlier ones set."""
    if idle is None:
        return None
    sender = "peer" if receiver == "us" else "us"
    events = []
    for d in ledger:
        if d["from"] == receiver and any(f[0] in ACK_ELICITING for p in d["packets"] for f in p["frames"] or []):
            events.append((d["t"], 1))
        elif d["from"] == sender and d["fate"] == "delivered" and d.get("arrived") is not None:
            if any(readable(p["space"], d["arrived"]) for p in d["packets"]):
                events.append((d["arrived"], 0))
    last, sent_since = None, False
    for at, is_send in sorted(events):
        if last is not None and at > last + idle:
            break
        if is_send and sent_since:
            continue
        last, sent_since = at, bool(is_send)
    return None if last is None else last + idle


def loss_facts(ledger, c, ours, deadlines=None):
    """[text] for each stretch of needed data that was sent and never delivered, with how many copies were sent. [deadlines]
    ({"us": ms, "peer": ms}, either may be None) is when each side had timed out: a copy that arrived after it was no delivery."""
    deadlines = deadlines or {}
    needed = needed_keys(c, ours)
    sent = collections.defaultdict(list)
    got = collections.defaultdict(list)
    copies = collections.defaultdict(list)
    late = collections.defaultdict(list)
    for d in ledger:
        for key, lo, hi in data_items(d):
            if not needed(key, d["from"]):
                continue
            sent[(d["from"], key)].append((lo, hi))
            copies[(d["from"], key)].append((lo, hi, d["t"]))
            if d["fate"] == "delivered":
                receiver = "us" if d["from"] == "peer" else "peer"
                deadline = deadlines.get(receiver)
                if deadline is not None and d.get("arrived") is not None and d["arrived"] > deadline:
                    late[(d["from"], key)].append((lo, hi, d["arrived"], deadline))
                else:
                    got[(d["from"], key)].append((lo, hi))
    facts = []
    for (sender, key), wanted in sorted(sent.items(), key=lambda kv: str(kv[0])):
        for lo, hi in uncovered(wanted, got[(sender, key)]):
            of = [t for (a, b, t) in copies[(sender, key)] if a < hi and b > lo]
            where = "peer to us" if sender == "peer" else "us to peer"
            label = "/".join(str(x) for x in key)
            tail = ""
            after = [(at, dl) for (a, b, at, dl) in late[(sender, key)] if a < hi and b > lo]
            if after:
                tail = f"; the copy that arrived, at {min(at for at, _ in after) / 1000:.3f} s, came after its receiver's idle deadline at {after[0][1] / 1000:.3f} s"
            facts.append(f"{where} {label} [{lo}, {hi}): {len(of)} cop{'y' if len(of) == 1 else 'ies'} sent, none delivered in time (last at {of[-1] / 1000:.3f} s){tail}" if tail else f"{where} {label} [{lo}, {hi}): {len(of)} cop{'y' if len(of) == 1 else 'ies'} sent, none delivered (last at {of[-1] / 1000:.3f} s)")
    return facts


def ignored_packets(ledger, receiver, held=None):
    """[(sender's packet, space, delivered at ms, receiver's next packet in the space)] for ack-eliciting packets that reached
    [receiver] intact ("us" or "peer") which no ACK the receiver ever sent covers, while the receiver sent a packet
    in the same space more than ACK_SLACK_MS later and had not begun closing. [held(raw space, space, ms)] says whether the
    receiver held the keys to read a packet delivered then; one it could not read is not owed an ACK (RFC 9001 §5.7: it
    may be dropped, or buffered until the keys exist). None: every packet is owed."""
    sender = "peer" if receiver == "us" else "us"
    acked = collections.defaultdict(list)
    closed_at = float("inf")
    sends = collections.defaultdict(list)
    for d in ledger:
        if d["from"] != receiver:
            continue
        for p in d["packets"]:
            for f in p["frames"] or []:
                if f[0] == "ack":
                    acked[space_of(p)] += [tuple(r) for r in f[1]]
                if f[0] == "close":
                    closed_at = min(closed_at, d["t"])
            sends[space_of(p)].append(d["t"])
    out = []
    for d in ledger:
        if d["from"] != sender or d["fate"] != "delivered":
            continue
        for p in d["packets"]:
            if p["pn"] is None or not any(f[0] in ACK_ELICITING for f in p["frames"] or []):
                continue
            space = space_of(p)
            if held is not None and not held(p["space"], space, d["arrived"] if d.get("arrived") is not None else d["t"]):
                continue
            if any(lo <= p["pn"] <= hi for lo, hi in acked[space]):
                continue
            later = [t for t in sends[space] if t > d["t"] + ACK_SLACK_MS]
            if later and d["t"] < closed_at:
                out.append((p["pn"], space, d["t"], later[0]))
    return out


def owed_at(ledger, at, ours):
    """[(key, lo, hi)] of our CRYPTO, STREAM and HANDSHAKE_DONE data sent before [at] ms (ledger time) that no ACK which had
    reached us by then covers, in a packet number space whose keys we still held (RFC 9001 §4.9: a server drops its Initial
    keys on processing a Handshake packet and its Handshake keys on sending HANDSHAKE_DONE; a client drops its Initial keys
    on sending a Handshake packet and its Handshake keys on receiving HANDSHAKE_DONE). Nothing owed: a probe has nothing
    to retransmit."""
    sent = [d for d in ledger if d["from"] == "us" and d["t"] < at]
    heard = [d for d in ledger if d["from"] == "peer" and d["arrived"] is not None and d["arrived"] <= at]
    spaces = lambda ds: {p["space"] for d in ds for p in d["packets"]}
    if ours == "server":
        initial_gone = "handshake" in spaces(heard)
        handshake_gone = any(f[0] == "handshake_done" for d in sent for p in d["packets"] for f in p["frames"] or [])
    else:
        initial_gone = "handshake" in spaces(sent)
        handshake_gone = any(f[0] == "handshake_done" for d in heard for p in d["packets"] for f in p["frames"] or [])
    acked = collections.defaultdict(set)
    for d in heard:
        for p in d["packets"]:
            for f in p["frames"] or []:
                if f[0] == "ack":
                    for lo, hi in f[1]:
                        acked[space_of(p)].update(range(lo, hi + 1))
    carried, covered = collections.defaultdict(list), collections.defaultdict(list)
    for d in sent:
        for p in d["packets"]:
            if p["pn"] is None:
                continue
            space = space_of(p)
            if (space == "initial" and initial_gone) or (space == "handshake" and handshake_gone):
                continue
            for key, lo, hi in data_items({"packets": [p]}):
                if key[0] == "crypto" and key[1] != space:
                    continue
                carried[key].append((lo, hi))
                if p["pn"] in acked[space]:
                    covered[key].append((lo, hi))
    return [(key, lo, hi) for key, ranges in carried.items() for lo, hi in uncovered(ranges, covered[key])]


def amplification_wait(ledger, due, sent):
    """Text for a probe due at [due] ms and sent at [sent] ms (ledger time) that the anti-amplification limit held back, or
    None. RFC 9000 §8.1: before the peer's address is validated (we processed none of its Handshake packets) a server
    sends at most three times the bytes it received from it, and RFC 9002 §6.2.2.1 leaves it no probe to send. Held back
    means: less than the probe's size left of the allowance when it was due, and enough once a datagram of the peer's
    arrived between then and the send."""
    ours = sorted((d["t"], d["bytes"]) for d in ledger if d["from"] == "us")
    arrivals = sorted((d["arrived"], d["bytes"], d["packets"]) for d in ledger if d["from"] == "peer" and d["arrived"] is not None)
    size = next((b for t, b in ours if abs(t - sent) <= 5.0), None)
    went = size is not None
    if size is None:  # the window runs to the connection's end: the next probe would have been as large as our last
        size = next((b for t, b in reversed(ours) if t <= due), None)
    if size is None:
        return None
    validated_at = min((a for a, _, packets in arrivals if any(p["space"] == "handshake" for p in packets)), default=float("inf"))
    if validated_at <= (sent if went else due):
        return None

    def allowance(at):
        return 3 * sum(b for a, b, _ in arrivals if a <= at) - sum(b for t, b in ours if t < at - 1e-9)

    left = allowance(due)
    if left >= size:
        return None
    if went:
        for a, _, _ in arrivals:
            if due < a <= sent + 1.0 and size <= allowance(a):
                return (f"the probe due at {due / 1000:.3f} s waited for the anti-amplification allowance (RFC 9000 §8.1: {left} bytes left, "
                        f"{size} needed; the peer's datagram at {a / 1000:.3f} s made room) and went at {sent / 1000:.3f} s")
        return None
    if all(allowance(a) < size for a, _, _ in arrivals if due < a <= sent):
        return (f"the probe due at {due / 1000:.3f} s could not go before the connection ended at {sent / 1000:.3f} s: the anti-amplification "
                f"allowance (RFC 9000 §8.1) was {left} bytes, {size} needed, and no datagram of the peer's made room")
    return None


def own_stateless_resets(ledger, c, origin_ms):
    """The datagrams of ours that are stateless resets: after our connection ended we hold no keys and answer a 1-RTT datagram of the
    peer's with one (RFC 9000 §10.3), alone in its datagram, smaller than what it answers (§10.3.3), one for one. They are no packets of
    the connection: nothing decrypts them and they can acknowledge nothing. None when the evidence does not say when it ended."""
    if c is None or c.get("end_ms") is None or "capture_minus_qlog_ms" not in c.get("wire", {}):
        return []
    ended = c["end_ms"] + c["wire"]["capture_minus_qlog_ms"] - origin_ms
    asked = sorted((d["arrived"], d["bytes"]) for d in ledger
                   if d["from"] == "peer" and d["fate"] == "delivered" and d.get("arrived") is not None and d["arrived"] > ended
                   and any(p["space"] == "1RTT" for p in d["packets"]))
    resets = []
    for d in sorted((d for d in ledger if d["from"] == "us" and d["t"] > ended), key=lambda d: d["t"]):
        if len(d["packets"]) != 1 or d["packets"][0]["space"] != "1RTT" or d["packets"][0]["frames"] is not None:
            continue
        answered = next((a for a in asked if a[0] <= d["t"] and a[1] > d["bytes"]), None)
        if answered is not None:
            asked.remove(answered)
            resets.append(d)
    return resets


def unreadable(ledger, c, ours):
    """How many packets the ledger could not decrypt, not counting the peer's Handshake and 1-RTT packets on a connection of
    our client that never received the ServerHello: no key was ever derived for them, by us or in our key log."""
    keyless_peer = ours == "client" and c is not None and c.get("rx_initial_crypto", 0) == 0
    n = sum(
        1 for d in ledger for p in d["packets"]
        if p["frames"] is None and not (keyless_peer and d["from"] == "peer" and p["space"] in ("handshake", "1RTT"))
    )
    # A stateless reset (RFC 9000 §10.3) is a datagram that looks like a 1-RTT packet and carries no frames: nothing decrypts it.
    # Our qlog counts the ones it read; that many of the peer's last unreadable 1-RTT datagrams are those, not a gap in the keys.
    resets = (c or {}).get("peer_stateless_resets", {}).get("datagrams", 0)
    solo = [d for d in ledger if d["from"] == "peer" and len(d["packets"]) == 1
            and d["packets"][0]["space"] == "1RTT" and d["packets"][0]["frames"] is None]
    return n - min(resets, len(solo))


def server_ids_per_client(ledger, ours):
    """{(client UDP port, client source id): [(first ms, server source id, [its datagrams])]} in order of first appearance: the
    source ids the server's long-header packets (Initial and Handshake; a Retry's is no connection's) gave to answer each client
    connection, which a long header names by its destination id (the client's source id)."""
    server = "peer" if ours == "client" else "us"
    found = collections.defaultdict(dict)
    for group in ledger["connections"].values():
        for d in group["datagrams"]:
            if d["from"] != server:
                continue
            for p in d["packets"]:
                if p["space"] in ("initial", "handshake") and p.get("scid") and p.get("dcid"):
                    ids = found[(group["port"], p["dcid"])]
                    entry = ids.setdefault(p["scid"], [d["t"], []])
                    entry[0] = min(entry[0], d["t"])
                    if not any(d is x for x in entry[1]):
                        entry[1].append(d)
    return {key: sorted((t, sid, ds) for sid, (t, ds) in ids.items()) for key, ids in found.items()}


def surplus_handshakes(te, ledger, ours):
    """[verdict] for a test whose every connection of ours finished: the runner's reason, when it is a handshake count, is judged
    here. Not a count above the expected one: [] (no connection of the ledger shows a failure, as before)."""
    counted = te.get("runner", {}).get("handshakes")
    if not counted or counted["got"] <= counted["expected"]:
        return []
    surplus = counted["got"] - counted["expected"]
    ids = server_ids_per_client(ledger, ours)
    extra = sum(len(answers) - 1 for answers in ids.values())
    where = "; ".join(f"port {port}: source id {answers[0][1]} then {', '.join(sid for _, sid, _ in answers[1:])}"
                      for (port, _), answers in sorted(ids.items()) if len(answers) > 1)
    if ours == "server":
        if extra:
            return [OurFault("one-connection-per-client", f"the runner counted {counted['got']} handshakes for {counted['expected']} expected and our server answered one client connection with more than one connection of its own ({where})")]
        return [Unexplained(f"the runner counted {counted['got']} handshakes for {counted['expected']} expected, and the ledger shows no client connection our server answered twice")]
    opened = len(te.get("connections", []))
    if opened != counted["expected"]:
        return [Unexplained(f"the runner counted {counted['got']} handshakes for {counted['expected']} expected and our client opened {opened} connection(s)")]
    runner = te.get("runner", {})
    code = te.get("exits", {}).get(ours)
    if code != 0 or any(runner.get(k) for k in ("missing_downloads", "empty_downloads", "download_checks_failed", "short_downloads")):
        return [Unexplained(f"the runner counted {counted['got']} handshakes for {counted['expected']} expected, but our client did not finish every download")]
    if extra != surplus:
        return [Unexplained(f"the runner counted {surplus} handshake(s) too many, and the ledger shows {extra} server source id(s) that answered a client connection another one had answered before")]
    arrived = [(sid, d) for (_, _), answers in ids.items() if len(answers) > 1 for _, sid, ds in answers[:-1] for d in ds if d["fate"] == "delivered"]
    if arrived:
        sid, d = arrived[0]
        return [Unexplained(f"the runner counted {surplus} handshake(s) too many, but the server's datagram with its earlier source id {sid} reached us at {d['arrived'] / 1000:.3f} s ({len(arrived)} of them): the earlier connection was not given up for loss")]
    sent = sum(len(ds) for answers in ids.values() if len(answers) > 1 for _, _, ds in answers[:-1])
    return [ExplainedByLoss(f"the runner counted {counted['got']} handshakes for {counted['expected']} expected: the server's {sent} datagram(s) with an earlier source id were all lost or corrupted, so it made a new connection for the same client ({where})")]


def judge_connection(port, c, ledger, ours, peer_role, h, origin_ms=0.0):
    verdicts = []
    if c is not None and not h.qlog_whole(c):
        return [Unexplained(f"connection on port {port}: our qlog is truncated, so what we did is unknown")]
    if c is not None and "wire" not in c:
        return [Unexplained(f"connection on port {port}: no wire facts (a capture or its key log is missing)")]
    resets = own_stateless_resets(ledger, c, origin_ms)
    ledger = [d for d in ledger if not any(d is r for r in resets)]
    n = unreadable(ledger, c, ours)
    if n:
        verdicts.append(Unexplained(f"connection on port {port}: {n} packet(s) of the ledger could not be decrypted"))
    if c is None:
        arrived = [d for d in ledger if d["from"] == "peer" and d["fate"] == "delivered"]
        if ours == "server" and arrived:
            return verdicts + [OurFault("read-intact-datagrams", f"port {port}: {len(arrived)} intact datagram(s) of the peer reached us, no connection of ours logged one")]
        if ours == "server":
            return verdicts + [ExplainedByLoss(f"port {port}: all {sum(1 for d in ledger if d['from'] == 'peer')} datagram(s) the peer sent were lost or corrupted; none reached us")]
        return verdicts + [Unexplained(f"port {port}: no connection of ours logged for the peer's datagrams")]
    q = c["qlog"]
    if c["wire"]["peer_packets_unread"] > 0:
        verdicts.append(OurFault("read-intact-datagrams", f"{q}: {c['wire']['peer_packets_unread']} intact packet(s) of the peer reached us in a space we held keys for and were not read"))
    waited = []
    if c["late_probes"] > 0:
        shift = c["wire"].get("capture_minus_qlog_ms", 0.0) - origin_ms
        windows = c.get("late_probe_windows", [])
        excuses = []
        for due, sent in windows:
            due, sent = due + shift, sent + shift
            if not owed_at(ledger, due, ours):
                excuses.append(f"the probe due at {due / 1000:.3f} s had nothing to carry: every CRYPTO, STREAM and HANDSHAKE_DONE byte of ours in a space we held keys for was acknowledged")
            else:
                excuses.append(amplification_wait(ledger, due, sent) if ours == "server" else None)
        waited = [x for x in excuses if x]
        unexcused = c["late_probes"] - len(waited)
        if unexcused > 0:
            verdicts.append(OurFault("probe-on-time", f"{q}: {unexcused} probe(s) later than the PTO, doubled per expiry, after the send before it"))
    if c["probes_missing_a_space"] > 0:
        verdicts.append(OurFault("probe-outstanding-data", f"{q}: {c['probes_missing_a_space']} probe burst(s) left out a packet number space with CRYPTO or STREAM data unacknowledged"))
    if any(close["code"] != 0 for close in c["local_closes"]):
        verdicts.append(OurFault("close", f"{q}: we closed with {sorted({(x['space'], x['code']) for x in c['local_closes'] if x['code'] != 0})}"))
    if peer_role == "client" and not h.answered_every_request(c):
        verdicts.append(OurFault("respond", f"{q}: {c['peer_bidi_streams_opened']} request stream(s) opened, {c['fin_sent_streams']} answered, {c.get('peer_unfinished_streams', 0)} left unfinished by the peer"))
    windows = c["wire"].get("key_windows")
    shift = c["wire"].get("capture_minus_qlog_ms", 0.0) - origin_ms

    def held(raw, space, at):
        window = windows.get(raw) or windows.get(space)
        return window is not None and window[0] + shift < at and (window[1] is None or at <= window[1] + shift)

    for pn, space, at, later in ignored_packets(ledger, "us", held if windows is not None else None):
        verdicts.append(OurFault("acknowledge", f"{q}: packet {pn} of the peer reached us intact in the {space} space at {at / 1000:.3f} s and we never acknowledged it, though we sent in that space at {later / 1000:.3f} s"))
    if any(isinstance(v, OurFault) for v in verdicts):
        return verdicts
    # A packet that reached the peer before it held the keys of its space (a 1-RTT packet before our Finished, RFC 9001 §5.7:
    # dropped, or kept until the keys exist) was never the peer's to acknowledge: it could not read it.
    peer_reads = readable_by_peer(ledger)
    for pn, space, at, later in ignored_packets(ledger, "peer", lambda raw, _space, when: peer_reads(raw, when)):
        verdicts.append(PeerFault("acknowledge", f"{q}: our packet {pn} reached the peer intact in the {space} space at {at / 1000:.3f} s; it never acknowledged it and sent in that space at {later / 1000:.3f} s"))
    idle = c["wire"].get("idle_timeout_ms")
    # A connection of ours whose handshake never completed ran by our own idle timeout: it never had the peer's.
    our_idle = idle if idle is not None else c["wire"].get("our_idle_timeout_ms")
    # The peer ran by its own limit where the evidence has it (its close in its qlog, or the handshake limit of that peer), not ours.
    peer_idle = c["wire"].get("peer_idle_timeout_ms", idle)
    deadlines = {"us": idle_deadline(ledger, "us", our_idle, lambda space, at: windows is None or held(space, space_of({"space": space}), at)),
                 "peer": idle_deadline(ledger, "peer", peer_idle, readable_by_peer(ledger))}
    facts = loss_facts(ledger, c, ours, deadlines) + waited
    if facts:
        verdicts.append(ExplainedByLoss(f"{q}: " + "; ".join(facts)))
    elif not any(isinstance(v, (PeerFault, Unexplained)) for v in verdicts):
        verdicts.append(Unexplained(f"{q}: every datum the failure needed reached its receiver, and no obligation of either side shows the ledger broken"))
    return verdicts


def judge(te, peer_role, h):
    """[verdict] for one attempt of a test that failed under a random-loss scenario; [] when the evidence is of another
    scenario. [h] supplies the gate's connection checks: qlog_whole, answered_every_request, failed_here."""
    if te is None:
        return [Unexplained("no evidence of this attempt")]
    if te.get("runner", {}).get("scenario") not in RANDOM_SCENARIOS:
        return []
    ours = "server" if peer_role == "client" else "client"
    ledger = te.get("ledger")
    if ledger is None:
        return [Unexplained("the evidence holds no packet ledger")]
    if "missing" in ledger:
        return [Unexplained(f"no packet ledger: {ledger['missing']}")]
    verdicts = []
    code = te.get("exits", {}).get(ours)
    if code is not None and (code in CRASH_EXITS or code not in ORDINARY_EXITS):
        verdicts.append(OurFault("process", f"our {ours} exited with {code}"))
    if te.get("runner", {}).get("wrong_content_downloads"):
        verdicts.append(OurFault("content", f"{te['runner']['wrong_content_downloads']} download(s) whose content differs from the file served"))
    by_scid = {c["wire"]["scid"]: c for c in te.get("connections", []) if "wire" in c and "scid" in c["wire"]}
    failing = 0
    for number, group in sorted(ledger["connections"].items(), key=lambda kv: int(kv[0])):
        c = next((by_scid[cid] for cid in group["cids"] if cid in by_scid), None)
        if c is not None and not h.failed_here(c, peer_role):
            continue
        failing += 1
        verdicts += judge_connection(f"{group['port']} (connection {number})", c, group["datagrams"], ours, peer_role, h, ledger["origin_ms"])
    if failing == 0 and not verdicts:
        verdicts += surplus_handshakes(te, ledger, ours) or [Unexplained("the test failed but no connection of the ledger shows a failure")]
    return verdicts

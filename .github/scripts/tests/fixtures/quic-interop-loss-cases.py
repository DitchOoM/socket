#!/usr/bin/env python3
"""Writes the evidence of one random-loss test as the gate's tests build it, for quic-interop-gate.test.sh.

Usage: quic-interop-loss-cases.py <out dir> <direction> <case>

Every case starts from a base in which a connection fails because the data it needed was lost, and changes one thing:
the base is ExplainedByLoss, each mutation is the named verdict. The ledger is written as quic-interop-ledger.py writes it.
"""
import json
import sys

OUR_SCID = "aa" * 8


def pk(space, pn, *frames):
    return {"space": space, "pn": pn, "frames": [list(f) for f in frames]}


def dg(t, sender, fate, packets, size=1200, arrived=None):
    return {"t": t, "from": sender, "fate": fate, "bytes": size, "packets": packets,
            "arrived": (t + 15.0 if arrived is None and fate != "lost" else arrived)}


def connection(**changes):
    c = {
        "qlog": "quiche-x.sqlog", "qlog_end": "whole", "close_reason": "Failed to establish connection",
        "our_streams_unfinished": 0, "fin_sent_streams": 0, "peer_bidi_streams_opened": 0, "peer_unfinished_streams": 0,
        "late_probes": 0, "probes_missing_a_space": 0, "local_closes": [], "rx_initial_crypto": 1,
        "wire": {"port": 40000, "scid": OUR_SCID, "capture_minus_qlog_ms": 0.0, "peer_packets_unread": 0},
    }
    c.update(changes)
    return c


def client_base():
    """Our client; the peer's Handshake flight (CRYPTO 0..725) is sent three times and lost three times."""
    return [
        dg(0, "us", "delivered", [pk("initial", 0, ("crypto", 0, 250))]),
        dg(100, "peer", "delivered", [pk("initial", 0, ("crypto", 0, 90))]),
        dg(100.1, "peer", "lost", [pk("handshake", 0, ("crypto", 0, 725))]),
        dg(300, "us", "delivered", [pk("initial", 1, ("ack", [[0, 0]]), ("ping",))]),
        dg(1100, "peer", "lost", [pk("handshake", 1, ("crypto", 0, 725))]),
        dg(1300, "us", "delivered", [pk("initial", 2, ("ack", [[0, 0]]), ("ping",))]),
        dg(3100, "peer", "lost", [pk("handshake", 2, ("crypto", 0, 725))]),
        dg(3300, "us", "delivered", [pk("initial", 3, ("ack", [[0, 0]]), ("ping",))]),
    ]


def server_base():
    """Our server answered a request (stream 0, 1024 bytes); every copy of the answer was lost."""
    return [
        dg(0, "peer", "delivered", [pk("initial", 0, ("crypto", 0, 250))]),
        dg(20, "us", "delivered", [pk("initial", 0, ("ack", [[0, 0]]), ("crypto", 0, 90)), pk("handshake", 0, ("crypto", 0, 700))]),
        dg(40, "peer", "delivered", [pk("handshake", 0, ("ack", [[0, 0]]), ("crypto", 0, 36)), pk("1RTT", 0, ("stream", 0, 0, 26, True))]),
        dg(60, "us", "delivered", [pk("1RTT", 0, ("ack", [[0, 0]]), ("handshake_done",))]),
        dg(80, "us", "lost", [pk("1RTT", 1, ("stream", 0, 0, 1024, True))]),
        dg(1100, "us", "lost", [pk("1RTT", 2, ("stream", 0, 0, 1024, True))]),
        dg(1200, "peer", "delivered", [pk("1RTT", 1, ("ack", [[0, 0]]), ("ping",))]),
        dg(3100, "us", "lost", [pk("1RTT", 3, ("ack", [[0, 1]]), ("stream", 0, 0, 1024, True))]),
        dg(3200, "peer", "delivered", [pk("1RTT", 2, ("ack", [[0, 0]]), ("ping",))]),
    ]


def build(direction, case):
    server = direction.endswith("server")
    datagrams = server_base() if server else client_base()
    c = connection(**({"close_reason": "idle", "fin_sent_streams": 1, "peer_bidi_streams_opened": 1, "our_streams_unfinished": 1} if server else {}))
    runner = {"scenario": "drop-rate"}
    exits = {"server" if server else "client": 1}
    ledger = None

    if case == "base":
        pass
    elif case == "late-probe":
        c["late_probes"], c["late_probe_windows"] = 1, [[1000.0, 4000.0]]
    elif case == "probe-missing-data":
        c["probes_missing_a_space"] = 1
    elif case == "read-intact":
        c["wire"]["peer_packets_unread"] = 1
    elif case == "no-ack":
        # Our acknowledgements cover nothing the peer sent; it sent an ack-eliciting packet that reached us.
        for d in datagrams:
            for p in d["packets"]:
                p["frames"] = [["ack", [[9, 9]]] if f[0] == "ack" and d["from"] == "us" else f for f in p["frames"]]
    elif case == "no-response":
        c.update(fin_sent_streams=0)
    elif case == "wrong-content":
        runner["wrong_content_downloads"] = 1
    elif case == "crash":
        exits = {"server" if server else "client": 139}
    elif case == "close-error":
        c["local_closes"] = [{"space": "transport", "code": 10}]
    elif case == "peer-ignores":
        # The peer received our packet and acknowledged nothing of ours, yet kept sending in that space.
        for d in datagrams:
            if d["from"] == "peer":
                for p in d["packets"]:
                    p["frames"] = [["ack", [[9, 9]]] if f[0] == "ack" else f for f in p["frames"]]
        datagrams.append(dg(3400, "peer", "delivered", [pk("1RTT" if server else "initial", 7, ("ack", [[9, 9]]), ("ping",))]))
        datagrams.append(dg(100, "us", "delivered", [pk("1RTT" if server else "initial", 20, ("ping",))]))
    elif case in ("unkeyed-1rtt", "keyed-1rtt"):
        # The peer's ack-eliciting 1-RTT packet 5 reaches us at 85 ms and nothing of ours ever acknowledges it; we send in the
        # space 1.5 s later. We hold the space's keys from 1000 ms (unkeyed: the packet came first, we could not read it,
        # RFC 9001 §5.7) or from 10 ms (keyed: we could, so it was ours to acknowledge).
        datagrams.append(dg(70, "peer", "delivered", [pk("1RTT", 5, ("ping",))], size=60))
        datagrams.append(dg(1500, "us", "delivered", [pk("1RTT", 9, ("ping",))], size=60))
        c["wire"]["key_windows"] = {"1RTT": [1000.0 if case == "unkeyed-1rtt" else 10.0, None]}
    elif case in ("late-copy", "timely-copy", "late-copy-late-probe", "late-copy-no-idle"):
        # Every copy of the needed data before the receiver's idle deadline is lost; one more arrives either after it (late-*)
        # or before it (timely). Client: the peer's Handshake CRYPTO, our own deadline (our last ack-eliciting send at 300 ms
        # and 5 s idle: 5.3 s). Server: our stream, the peer's deadline (its last ack-eliciting send at 1200 ms and 1.5 s idle:
        # 2.7 s). The copy is sent 10 ms before it arrives (15 ms in flight).
        idle = 5000.0 if not server else 1500.0
        sent_at = 3990.0 if case == "timely-copy" and not server else 6000.0
        if server:
            sent_at = 1985.0 if case == "timely-copy" else 3490.0
            datagrams.append(dg(sent_at, "us", "delivered", [pk("1RTT", 4, ("stream", 0, 0, 1024, True))]))
        else:
            datagrams.append(dg(sent_at, "peer", "delivered", [pk("handshake", 3, ("crypto", 0, 725))]))
        if case != "late-copy-no-idle":
            c["wire"]["idle_timeout_ms"] = idle
        if case == "late-copy-late-probe":
            c["late_probes"], c["late_probe_windows"] = 1, [[1000.0, 4000.0]]
    elif case in ("finished-lost", "finished-lost-no-reset", "finished-lost-reset-quiet"):
        # CI run 51721549725, our client against a peer whose server never received our Finished (every copy corrupted but
        # the last, which came after the peer's 5 s idle limit): our 1-RTT requests, sent as their own datagrams beside each
        # Finished, reached a peer that held no 1-RTT keys, so it could not acknowledge them (RFC 9001 §5.7). The peer's
        # last datagram is its stateless reset (RFC 9000 §10.3), which nothing decrypts. Client only.
        datagrams = [
            dg(0, "us", "delivered", [pk("initial", 0, ("crypto", 0, 250))]),
            dg(100, "peer", "delivered", [pk("initial", 0, ("crypto", 0, 90)), pk("handshake", 0, ("crypto", 0, 725))]),
            dg(120, "us", "delivered", [pk("initial", 1, ("ack", [[0, 0]]))]),
            dg(130, "us", "lost", [pk("handshake", 0, ("ack", [[0, 0]]), ("crypto", 0, 36)), pk("1RTT", 1, ("stream", 0, 0, 23, True))]),
            dg(131, "us", "delivered", [pk("1RTT", 2, ("stream", 0, 0, 23, True))], size=54),
            dg(140, "us", "delivered", [pk("handshake", 3, ("ack", [[0, 0]]))], size=55),
            dg(1130, "us", "lost", [pk("handshake", 4, ("ack", [[0, 0]]), ("crypto", 0, 36)), pk("1RTT", 5, ("stream", 0, 0, 23, True))]),
            dg(1131, "us", "delivered", [pk("1RTT", 6, ("stream", 0, 0, 23, True))], size=54),
            dg(3130, "us", "lost", [pk("handshake", 7, ("ack", [[0, 0]]), ("crypto", 0, 36)), pk("1RTT", 8, ("stream", 0, 0, 23, True))]),
            dg(3131, "us", "delivered", [pk("1RTT", 9, ("stream", 0, 0, 23, True))], size=54),
            dg(7000, "us", "delivered", [pk("handshake", 10, ("ack", [[0, 0]]), ("crypto", 0, 36)), pk("1RTT", 11, ("stream", 0, 0, 23, True))], size=152),
            dg(7016, "peer", "delivered", [{"space": "1RTT", "pn": None, "frames": None}], size=49),
        ]
        c["wire"]["idle_timeout_ms"] = 5000.0
        c["peer_stateless_resets"] = {"datagrams": 0 if case == "finished-lost-no-reset" else 1, "id_seqs": [0]}
        if case == "finished-lost-reset-quiet":  # the reset reached us and our qlog counted it, but the peer sent no more: same verdict
            del c["peer_stateless_resets"]["id_seqs"]
    elif case in ("own-reset", "own-reset-too-large", "own-reset-while-open", "own-reset-unasked"):
        # CI run 52226228159, lsquic's client against our server: our connection ended (here at 5000 ms), the client sent on, and
        # each of its 1-RTT datagrams that arrived was answered with a stateless reset, one byte smaller.
        c["end_ms"] = 9000.0 if case == "own-reset-while-open" else 5000.0
        c["wire"]["capture_minus_qlog_ms"] = 0.0
        if case != "own-reset-unasked":
            datagrams.append(dg(6000, "peer", "delivered", [pk("1RTT", 24, ("ping",))], size=62))
        datagrams.append(dg(6016, "us", "delivered", [{"space": "1RTT", "pn": None, "frames": None}], size=62 if case == "own-reset-too-large" else 61))
    elif case.startswith("extra-handshake"):
        # CI run 52250186102, aioquic's server against our client (handshakecorruption): the runner counts the server's Initial source
        # ids. Every datagram the server answered a client connection with was corrupted, it dropped that connection and made a new one
        # for the same client (same client source id and port) when the next Initial arrived: one connection of ours, two ids.
        # The connection finished and delivered; the runner says it expected 1 handshake and got 2.
        def ids(p, dcid, scid):
            return dict(p, dcid=dcid, scid=scid)
        client_id, first, second = "cc" * 8, "e5" * 8, "58" * 8
        earlier_fate = "delivered" if case == "extra-handshake-answer-arrived" else "corrupted"
        answered = [
            dg(0, "us", "delivered", [ids(pk("initial", 0, ("crypto", 0, 250)), "dd" * 8, client_id)]),
            dg(100, "peer", earlier_fate, [ids(pk("initial", 0, ("crypto", 0, 90)), client_id, first), ids(pk("handshake", 1, ("crypto", 0, 725)), client_id, first)]),
            dg(1100, "peer", "lost", [ids(pk("initial", 2, ("crypto", 0, 90)), client_id, first)]),
            dg(5000, "us", "delivered", [ids(pk("initial", 1, ("crypto", 0, 250)), "dd" * 8, client_id)]),
            dg(5100, "peer", "delivered", [ids(pk("initial", 0, ("crypto", 0, 90)), client_id, second), ids(pk("handshake", 1, ("crypto", 0, 725)), client_id, second)]),
        ]
        if direction.endswith("server"):
            for d in answered:
                d["from"] = "peer" if d["from"] == "us" else "us"
        datagrams = answered
        runner["handshakes"] = {"expected": 1, "got": 3 if case == "extra-handshake-two-extra" else 2}
        if case == "extra-handshake-lower":
            runner["handshakes"] = {"expected": 2, "got": 1}
        exits = {"server" if server else "client": 0}
        c = connection(close_reason="idle" if server else "", first_request_ms=10.0, wire={"port": 40000, "scid": OUR_SCID, "capture_minus_qlog_ms": 0.0, "peer_packets_unread": 0, "key_windows": {"1RTT": [10.0, None]}})
        extra_connections = [dict(c), dict(c)] if case == "extra-handshake-opened-two" else [c]
        if case == "extra-handshake-missing-download":
            runner["missing_downloads"] = 1
    elif case == "truncated-qlog":
        c["qlog_end"] = "truncated"
    elif case == "no-keys":
        ledger = {"missing": "no TLS key log"}
    elif case == "no-capture":
        ledger = {"missing": "a simulator capture is absent"}
    elif case == "no-ledger":
        ledger = False
    elif case == "undecodable":
        datagrams.append(dg(3400, "us", "delivered", [{"space": "1RTT", "pn": None, "frames": None}]))
    elif case == "all-delivered":
        for d in datagrams:
            if d["fate"] == "lost":
                d["fate"], d["arrived"] = "delivered", d["t"] + 15.0
    elif case == "deterministic":
        runner["scenario"] = "simple-p2p"
    elif case in ("amplification", "amplification-validated", "amplification-room", "nothing-owed"):
        # A server holding three datagrams (3 x 1200 received) answered with three (3600), and its next probe, due at
        # 4000 ms, never went before the connection ended at 9000 ms.
        datagrams = [
            dg(0, "peer", "delivered", [pk("initial", 0, ("crypto", 0, 250))]),
            dg(20, "us", "lost", [pk("initial", 0, ("ack", [[0, 0]]), ("crypto", 0, 90)), pk("handshake", 0, ("crypto", 0, 700))]),
            dg(1000, "us", "lost", [pk("initial", 1, ("crypto", 0, 90))]),
            dg(2000, "us", "lost", [pk("initial", 2, ("crypto", 0, 90))]),
            dg(2500, "peer", "lost", [pk("handshake", 0, ("crypto", 0, 36))]),
        ]
        c = connection(close_reason="Failed to establish connection", late_probes=1, late_probe_windows=[[4000.0, 9000.0]])
        if case == "amplification-validated":
            # A Handshake packet validated the address; its acknowledgement covers none of our data.
            datagrams.append(dg(1500, "peer", "delivered", [pk("handshake", 1, ("ack", [[9, 9]]))], size=60))
        if case == "nothing-owed":
            # The same, but it acknowledges our Handshake CRYPTO: nothing is left to probe with.
            datagrams.append(dg(1500, "peer", "delivered", [pk("handshake", 1, ("ack", [[0, 0]]))], size=60))
        if case == "amplification-room":
            datagrams.append(dg(3000, "peer", "delivered", [pk("initial", 5, ("ping",))], size=1200))
    else:
        raise SystemExit(f"unknown case {case}")

    if ledger is None:
        ledger = {"origin_ms": 0.0, "connections": {"1": {"port": 40000, "cids": [OUR_SCID], "datagrams": sorted(datagrams, key=lambda d: d["t"])}}}
    test = {"connections": extra_connections if case.startswith("extra-handshake") else [c], "exits": exits, "migrations": [], "runner": runner}
    if ledger is not False:
        test["ledger"] = ledger
    return test


def main(argv):
    out, direction, case = argv[1:4]
    peer = "peer"
    with open(f"{out}/{direction}__{peer}.evidence.json", "w") as f:
        json.dump({"direction": direction, "peer": peer, "tests": {"handshakeloss": build(direction, case)}}, f)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

#!/usr/bin/env python3
"""The QUIC interop gate: the runner's verdict for every cell, judged against a checked-in expectation.

A cell is one direction, one peer and one test. A direction may carry a lane prefix (macos-arm64-our-client)
for the native lanes that run without the runner (test-harness/quic-interop/native-pair.py):
  our-client            our client against the peer's server
  our-server            the peer's client against our server
  our-client-migrating  our client's `transfer` with ten active migrations (QuicInteropEndpoint.kt), plus the
                        pseudo-test `active-migration`: every move the client made succeeded; and, for a peer whose
                        expectations name it, `active-migration-first-six`: none of the first six moves failed

  our-server-raised-streams  `multiplexing` against our server advertising 128 bidirectional streams
                        (SERVER_PARAMS=streams=raised), beside the standard 100 in our-server

Expectations (test-harness/quic-interop/expectations.json) map direction -> peer -> test -> one of
  "pass"                         must succeed
  "unsupported"                  one side does not implement it
  {"known-failure": <reason>}    fails today, for the stated reason
  {"flaky": <reason>}            passes, or fails for the stated reason; a proven flaky reason may add
                                 "pass-signature": {"kind": ...}, and then a pass must match it too
where <reason> is {"why": "<why>", "signature": {"kind": ..., ...}} (proven: a failure must match the
signature in the cell's evidence, written by quic-interop-evidence.py; a failure that does not is a REGRESSION;
SIGNATURES lists the kinds and what each checks) or "<why>" (unproven: any failure is accepted). Unproven is a
transition: every run lists each unproven entry by name, and a pull request that adds one says in the pull
request what evidence is missing.

Verdicts: a cell expected to pass that fails (and fails its one retry), turns unsupported, or was skipped is a
REGRESSION. A cell whose expectation no longer matches (a known failure that passes, an unsupported test that
now runs) is STALE: the file must be updated, so it is never silently out of date. A cell that ran but has no
expectation is NEW. REGRESSION, NEW and MISSING always fail the gate; STALE fails it with --stale=fail.

A test run under a scenario that loses or corrupts datagrams at random (the evidence's runner.scenario is drop-rate or
corrupt-rate) is judged from the packet ledger instead of by luck: quic-interop-verdict.py reads the simulator's two captures
and our qlog and names OurFault (blocks), Unexplained (blocks), ExplainedByLoss and PeerFault (do not). It decides a cell
expected to pass that failed, and a flaky or known-failure cell whose signature did not match; a signature that matches is
accepted as before. A copy of needed data that arrives after its receiver's idle deadline (RFC 9000 §10.1, computed from the
ledger and the idle timeouts in our qlog) is no delivery. Every failed attempt is listed, with the ledger facts, in the job summary. The one retry stays.

Subcommands:
  retry <expectations> <direction> <peer> <runner.json>   tests to run once more: expected to pass, did not
  ran <runner.json>                                       exits 1 when every test was skipped (the runner found the
                                                          peer not compliant): the cell did not run, so it is no result
  judge <expectations> <results-dir> [--stale=warn|fail] [--record=<file>]
  merge <out-dir> <shard-dir>...                          a cell run in shards (each a job of its own, each with its own
                                                          share of the tests) becomes the one cell's files in <out-dir>,
                                                          which judge reads as it reads an unsharded run
"""
import enum
import importlib.util
import json
from dataclasses import dataclass
import os
import re
import shutil
import sys

MIGRATION_TEST = "active-migration"
FIRST_MOVES_TEST = "active-migration-first-six"
FIRST_MOVES = 6
MIGRATION_TESTS = (MIGRATION_TEST, FIRST_MOVES_TEST)
CELL_FILE = re.compile(r"((?:[a-z0-9]+-)*our-(?:client-migrating|client|server-raised-streams|server))__([^.]+)\.json")
STREAM_LIMIT_ERROR = 0x4
FRAME_ENCODING_ERROR = 0x7
SIGNAL_EXIT_BASE = 128


_SIBLINGS = {}


def sibling(name):
    """A script of this directory loaded as a module, once (their file names have dashes)."""
    if name in _SIBLINGS:
        return _SIBLINGS[name]
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), os.path.join(os.path.dirname(os.path.abspath(__file__)), name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    _SIBLINGS[name] = module
    return module


TRANSPORT_SPACE = "transport"  # the qlog's name for a CONNECTION_CLOSE of type 0x1c (quic-interop-evidence.py)
PROTOCOL_VIOLATION = 10  # RFC 9000 section 20.1
PEER_PATH_STATE_ERROR = "InvalidState"  # stock quiche's name for a path state it cannot go on from


def qlog_whole(c):
    """Whether the connection's qlog was written out whole, so what it does not show did not happen and its last event
    is the connection's end. A truncated one (quic-interop-evidence.py's "qlog_end") proves no absence and no end time;
    evidence written before the marker existed carries none and is judged as it always was."""
    return c.get("qlog_end", "whole") == "whole"


class ExpectationError(Exception):
    """expectations.json holds an entry this gate cannot judge."""


@dataclass(frozen=True)
class Matched:
    """The evidence shows the signature's failure; [shown] says what it saw."""

    shown: str


@dataclass(frozen=True)
class NotMatched:
    """The evidence does not show the signature's failure."""


class Signal(enum.Enum):
    SIGABRT = 6
    SIGBUS = 7
    SIGKILL = 9
    SIGSEGV = 11


class PeerExceededStreamLimit:
    """Our endpoint closed with STREAM_LIMIT_ERROR after the peer opened more bidirectional streams than we
    ever allowed: our initial_max_streams_bidi and every MAX_STREAMS we sent were below the count it opened."""

    kind = "peer-exceeded-stream-limit"

    def __init__(self, fields):
        if fields:
            raise ExpectationError(f"{self.kind} takes no fields, got {sorted(fields)}")

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            allowed = max(c["local_initial_max_streams_bidi"], c["max_streams_bidi_sent"])
            closed = {"space": "transport", "code": STREAM_LIMIT_ERROR} in c["local_closes"]
            if closed and c["peer_bidi_streams_opened"] > allowed:
                return Matched(f"peer opened {c['peer_bidi_streams_opened']} bidi streams, allowed {allowed}; we closed 0x4")
        return NotMatched()


class PeerProcessDied:
    """The peer's container exited on the named signal (exit code 128 + signal)."""

    kind = "peer-process-died"

    def __init__(self, fields):
        if set(fields) != {"signal"}:
            raise ExpectationError(f"{self.kind} takes exactly a signal, got {sorted(fields)}")
        try:
            self.signal = Signal[fields["signal"]]
        except KeyError:
            raise ExpectationError(f"{self.kind}: unknown signal {fields['signal']!r}") from None

    def match(self, test_evidence, peer_role):
        exits = test_evidence.get("exits", {})
        if peer_role in exits and exits[peer_role] == SIGNAL_EXIT_BASE + self.signal.value:
            return Matched(f"peer {peer_role} exited with {exits[peer_role]} ({self.signal.name})")
        return NotMatched()


class MigrationRefusedPeerForbids:
    """Our client made no move because the peer's transport parameters forbid active migration: every
    connection's remote disable_active_migration is set, and the client's typed result for its first move is
    PeerForbids with none succeeding."""

    kind = "migration-refused-peer-forbids"

    def __init__(self, fields):
        if fields:
            raise ExpectationError(f"{self.kind} takes no fields, got {sorted(fields)}")

    def match(self, test_evidence, peer_role):
        connections = test_evidence.get("connections", [])
        forbidden = bool(connections) and all(c["remote_disable_active_migration"] for c in connections)
        refused = [m for m in test_evidence.get("migrations", []) if m["succeeded"] == 0 and m.get("first_unmoved") == "PeerForbids"]
        if forbidden and refused:
            return Matched("peer sets disable_active_migration; our first move: PeerForbids")
        return NotMatched()


class MigrationOutOfIdsPeerRetiredNothing:
    """Our client made one move fewer than the peer's active_connection_id_limit, then answered its next move with
    NoSpareConnectionId, on a connection whose peer retired no id of ours unasked. A fingerprint only, not a cause: run
    47571001464 (msquic) ran out the same way after an unasked retirement. Its cause there was ours, fixed since: a peer's
    Retire Prior To had moved each path onto another of its ids, and the client retired the id the path was made with,
    so every path it left kept one."""

    kind = "migration-out-of-ids-peer-retired-nothing"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        connections = test_evidence.get("connections", [])
        if not connections or any(c["peer_unasked_retirements"] for c in connections):
            return NotMatched()
        limits = {c["remote_active_connection_id_limit"] for c in connections}
        for m in test_evidence.get("migrations", []):
            if m.get("first_unmoved") == "NoSpareConnectionId" and {m["succeeded"] + 1} == limits:
                return Matched(
                    f"no unasked RETIRE_CONNECTION_ID from the peer; {m['succeeded']} moves, then NoSpareConnectionId "
                    f"at its active_connection_id_limit {m['succeeded'] + 1}"
                )
        return NotMatched()


class MigrationPeerRetiredUnasked:
    """A pass signature: every move succeeded on a connection whose peer retired an id of ours that no Retire Prior
    To of ours asked for. A fingerprint only: an unasked retirement does not make the moves succeed (run 47571001464)."""

    kind = "migration-peer-retired-unasked"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        retired = sum(c["peer_unasked_retirements"] for c in test_evidence.get("connections", []))
        moved = [m for m in test_evidence.get("migrations", []) if m["attempted"] > 0 and m["succeeded"] == m["attempted"]]
        if retired and moved:
            return Matched(f"the peer retired {retired} id(s) of ours unasked; {moved[0]['succeeded']} of {moved[0]['attempted']} moves")
        return NotMatched()


class MigrationPeerNeverAnsweredPathChallenge:
    """Our client's first move was never carried (the typed result Hung) on a connection that stayed open, the peer
    closing nothing, while we sent at least min_challenges PATH_CHALLENGEs on the new path and not one
    PATH_RESPONSE came back: the peer, which kept sending on the old path, left every probe unanswered."""

    kind = "migration-peer-never-answered-path-challenge"

    def __init__(self, fields):
        if set(fields) != {"min_challenges"}:
            raise ExpectationError(f"{self.kind} takes exactly min_challenges, got {sorted(fields)}")
        self.min_challenges = positive_int(self.kind, {"min_challenges": fields["min_challenges"]}, "min_challenges")

    def match(self, test_evidence, peer_role):
        hung = [m for m in test_evidence.get("migrations", []) if m.get("first_unmoved") == "Hung"]
        for c in test_evidence.get("connections", []):
            unanswered = c.get("path_challenges_tx", 0) >= self.min_challenges and c.get("path_responses_rx", 0) == 0
            if hung and unanswered and not c["peer_closes"]:
                return Matched(
                    f"{c['qlog']}: {c['path_challenges_tx']} PATH_CHALLENGEs of ours, no PATH_RESPONSE; "
                    f"the first move was Hung ({hung[0]['succeeded']} of {hung[0]['attempted']} moves)"
                )
        return NotMatched()


class MigrationPeerKeptLeftPath:
    """Our client's move after the last its peer has a path slot for was never carried (the typed result Hung): the peer, a stock
    quiche server, gave a path we had left another of our ids when we retired the one it had, so that path never made room. It had made
    one path for each id it may hold (its active_connection_id_limit: the first path and one for each move that succeeded), sent no
    PATH_CHALLENGE for the move that hung, and closed nothing. Our own quiche carries a patch against it (0013-retire-dcid-no-relink)."""

    kind = "migration-peer-kept-left-path"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        relinked = test_evidence.get("peer_relinked_paths", [])
        connections = test_evidence.get("connections", [])
        hung = [m for m in test_evidence.get("migrations", []) if m.get("first_unmoved") == "Hung"]
        if not relinked or len(hung) != 1 or len(connections) != 1 or connections[0]["peer_closes"]:
            return NotMatched()
        moved, c = hung[0]["succeeded"], connections[0]
        full = moved + 1 == c["remote_active_connection_id_limit"]
        if full and c["path_challenges_rx"] == moved and c["path_challenges_tx"] > moved:
            r = relinked[0]
            return Matched(
                f"the peer's log: path ID {r['path']} changed DCID: old seq num {r['from_seq']} new seq num {r['to_seq']}; its "
                f"{moved + 1} path slots were full after {moved} moves, and move {moved + 1} was Hung"
            )
        return NotMatched()


class PeerResetPathItNeverValidated:
    """The peer held the path of our last move at its anti-amplification limit and then answered us with stateless
    resets: until its first reset it sent at least min_kb KiB to the port we last moved to, all the while between
    PINNED_SHARE and 1 of three times what it received from there (RFC 9000 §8: three times, until the address is
    validated), and at least one datagram of its bore a reset token it gave the connection (RFC 9000 §10.3). It never
    validated our new address, and dropped the connection rather than fall back."""

    kind = "peer-reset-path-it-never-validated"

    def __init__(self, fields):
        self.min_bytes = positive_int(self.kind, fields, "min_kb") * 1024

    def match(self, test_evidence, peer_role):
        resets = [c["peer_stateless_resets"] for c in test_evidence.get("connections", []) if "peer_stateless_resets" in c]
        reset = sum(r["datagrams"] for r in resets)
        for d in test_evidence.get("peer_new_destinations", []):
            sent, received = d.get("peer_bytes", 0), d.get("our_bytes", 0)
            limit = AMPLIFICATION_FACTOR * received
            if d["last_to"] and reset and sent >= self.min_bytes and PINNED_SHARE * limit <= sent <= limit:
                seqs = sorted({s for r in resets for s in r["id_seqs"]})
                return Matched(
                    f"the peer sent {sent} bytes to {d['to']}, {sent / received:.3f} times the {received} it received "
                    f"from there, then {reset} stateless reset(s) with the token of its id(s) {seqs}"
                )
        return NotMatched()


NOT_ESTABLISHED = "Failed to establish connection"
SMALLEST_SERVER_HELLO = 90
MIN_INITIAL_DATAGRAM = 1200
AMPLIFICATION_FACTOR = 3
# A peer held at its anti-amplification limit sends at least this share of it: it spends the allowance at each receipt.
PINNED_SHARE = 0.95


def no_fields(kind, fields):
    if fields:
        raise ExpectationError(f"{kind} takes no fields, got {sorted(fields)}")


def positive_int(kind, fields, name):
    if set(fields) != {name} or not isinstance(fields[name], int) or fields[name] <= 0:
        raise ExpectationError(f"{kind} takes exactly a positive integer {name}, got {fields!r}")
    return fields[name]


class PeerSilentUntilOurTimeout:
    """Nothing of ours was in flight and the peer sent nothing for at least silence_s seconds before the connection
    ended, and we never waited more than our_wait_s to send again while data of ours was in flight: the next move
    was the peer's (its handshake data or a response), and it made none in time."""

    kind = "peer-silent-until-our-timeout"

    def __init__(self, fields):
        if set(fields) != {"silence_s", "our_wait_s"}:
            raise ExpectationError(f"{self.kind} takes exactly silence_s and our_wait_s, got {sorted(fields)}")
        self.silence_ms = positive_int(self.kind, {"silence_s": fields["silence_s"]}, "silence_s") * 1000
        self.our_wait_ms = positive_int(self.kind, {"our_wait_s": fields["our_wait_s"]}, "our_wait_s") * 1000

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            if not qlog_whole(c) or "last_rx_ms" not in c or "end_ms" not in c or c["bytes_in_flight_at_end"] != 0:
                continue
            if c["longest_wait_in_flight_ms"] > self.our_wait_ms:
                continue
            silent = c["end_ms"] - c["last_rx_ms"]
            if silent >= self.silence_ms:
                return Matched(f"nothing of ours in flight; the peer was silent {silent / 1000:.1f} s until {c['qlog']} ended")
        return NotMatched()


class PeerNeverResentServerHello:
    """Our client's handshake never completed: the server acknowledged our Initial packets but no Initial packet of
    its carrying CRYPTO data (its ServerHello) ever arrived, so it never sent it again after losing it."""

    kind = "peer-never-resent-server-hello"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            if c.get("close_reason") == NOT_ESTABLISHED and c["rx_initial_crypto"] == 0 and c["rx_initial_acks"] > 0:
                return Matched(f"{c['qlog']}: {c['rx_initial_acks']} Initial acknowledgements, no ServerHello")
        return NotMatched()


class PeerAckedInitialsWithoutServerHello:
    """Our client's handshake never completed in min_wait_s seconds or more: the server kept acknowledging our Initial
    packets (at least min_acks of them, so our probes never went unanswered) but none of its Initial packets carried
    CRYPTO data (its ServerHello) and no Handshake packet reached us, so it never sent the lost ServerHello again. The
    connection ended with the runner's time limit or with our own handshake timeout (a NO_ERROR close of ours at
    min_wait_s or later); a connection we closed sooner, or on any stated reason, is not this."""

    kind = "peer-acked-initials-without-server-hello"

    def __init__(self, fields):
        if set(fields) != {"min_acks", "min_wait_s"}:
            raise ExpectationError(f"{self.kind} takes exactly min_acks and min_wait_s, got {sorted(fields)}")
        self.min_acks = positive_int(self.kind, {"min_acks": fields["min_acks"]}, "min_acks")
        self.min_wait_s = positive_int(self.kind, {"min_wait_s": fields["min_wait_s"]}, "min_wait_s")

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            if (
                qlog_whole(c)
                and all(close == {"code": 0, "space": "transport"} for close in c["local_closes"])
                and "close_reason" not in c
                and c["rx_initial_crypto"] == 0
                and c["rx_handshake_crypto"] == 0
                and c["rx_initial_acks"] >= self.min_acks
                and c["end_ms"] >= self.min_wait_s * 1000
            ):
                return Matched(
                    f"{c['qlog']}: {c['rx_initial_acks']} Initial acknowledgements over {c['end_ms'] / 1000:.1f} s, "
                    f"no ServerHello, {'closed by us with NO_ERROR' if c['local_closes'] else 'no close'}"
                )
        return NotMatched()


class PeerFinishedNeverArrived:
    """A connection our server never answered on: the client acknowledged our Handshake packets but none of its own
    carrying CRYPTO data (its Finished) ever arrived, so it never sent it again after losing it."""

    kind = "peer-finished-never-arrived"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            if c["fin_sent_streams"] == 0 and c["rx_handshake_crypto"] == 0 and c["rx_handshake_acks"] > 0:
                return Matched(f"{c['qlog']}: {c['rx_handshake_acks']} Handshake acknowledgements, no Finished")
        return NotMatched()


class PeerResetDuplicatedRequest:
    """The peer reset a request stream with final size 0 after we had sent the request's first bytes more than once:
    it reacted to a duplicate STREAM frame, which RFC 9000 §2.2 has a receiver discard."""

    kind = "peer-reset-duplicated-request"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            for r in c["peer_resets"]:
                if r["final_size"] == 0 and r["our_copies"] > 1:
                    return Matched(f"{c['qlog']}: reset of stream {r['stream_id']} after {r['our_copies']} copies of its request")
        return NotMatched()


class PeerBackendClosedIdleRequest:
    """The peer server reset request streams of ours with final size 0, and its log shows exactly as many requests
    that its frontend read whole and its backend closed with no response, each after the backend had been idle at
    least idle_s since the exchange before: the backend closed its idle keep-alive connection under the request."""

    kind = "peer-backend-closed-idle-request"

    def __init__(self, fields):
        self.idle_ms = positive_int(self.kind, fields, "idle_s") * 1000

    def match(self, test_evidence, peer_role):
        resets = [r for c in test_evidence.get("connections", []) for r in c["peer_resets"] if r["final_size"] == 0]
        dropped = test_evidence.get("peer_backend_unanswered", [])
        idle = all(d.get("backend_idle_ms", 0) >= self.idle_ms for d in dropped)
        if peer_role != "server" or not resets or len(dropped) != len(resets) or not idle:
            return NotMatched()
        shown = ", ".join(f"{d['path']} after {d['backend_idle_ms'] / 1000:.2f} s idle" for d in dropped)
        return Matched(f"{len(resets)} reset(s) with final size 0; the peer's backend closed, unanswered: {shown}")


class PeerCountedExtraHandshake:
    """The runner counted more handshakes than requests, while our client opened exactly one connection per request:
    the peer answered one of our connections twice, with a second connection of its own."""

    kind = "peer-counted-extra-handshake"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        counted = test_evidence.get("runner", {}).get("handshakes")
        ours = len(test_evidence.get("connections", []))
        if counted and counted["got"] > counted["expected"] == ours:
            return Matched(f"runner counted {counted['got']} handshakes for our {ours} connections")
        return NotMatched()


class PeerUsedFewerConnections:
    """The runner counted fewer handshakes than the test asks for, and our server saw fewer connections than that
    too: the peer's client fetched its files over fewer connections than the test requires."""

    kind = "peer-used-fewer-connections"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        counted = test_evidence.get("runner", {}).get("handshakes")
        opened = len(test_evidence.get("connections", []))
        if counted and counted["got"] < counted["expected"] and 0 < opened < counted["expected"]:
            return Matched(f"runner counted {counted['got']} of {counted['expected']} handshakes; the peer opened {opened} connection(s)")
        return NotMatched()


class RunnerTimeLimitWhileWeAnswered:
    """The runner stopped the test at its time limit while our server had answered every request it received within
    answer_ms: the time went to the peer's client."""

    kind = "runner-time-limit-while-we-answered"

    def __init__(self, fields):
        self.answer_ms = positive_int(self.kind, fields, "answer_ms")

    def match(self, test_evidence, peer_role):
        limit = test_evidence.get("runner", {}).get("time_limit_s")
        answers = [c["max_answer_ms"] for c in test_evidence.get("connections", []) if "max_answer_ms" in c]
        if limit and answers and max(answers) <= self.answer_ms:
            return Matched(f"runner stopped at {limit} s; our slowest answer took {max(answers):.0f} ms")
        return NotMatched()


class PeerRequestArrivedLate:
    """The peer's client sent its first request at least after_s seconds after our server confirmed the handshake
    (sent HANDSHAKE_DONE): the client spent the connection's life on its own retransmission timers."""

    kind = "peer-request-arrived-late"

    def __init__(self, fields):
        self.after_ms = positive_int(self.kind, fields, "after_s") * 1000

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            if "handshake_done_sent_ms" in c and "first_request_ms" in c:
                late = c["first_request_ms"] - c["handshake_done_sent_ms"]
                if late >= self.after_ms:
                    return Matched(f"{c['qlog']}: the first request arrived {late / 1000:.1f} s after our HANDSHAKE_DONE")
        return NotMatched()


class SimLostEveryDatagramToUs:
    """A connection of ours received nothing, and the simulator corrupted or dropped every one of at least
    min_datagrams datagrams it carried to one of our ports."""

    kind = "sim-lost-every-datagram-to-us"

    def __init__(self, fields):
        self.min_datagrams = positive_int(self.kind, fields, "min_datagrams")

    def match(self, test_evidence, peer_role):
        deaf = [c for c in test_evidence.get("connections", []) if c["rx_packets"] == 0]
        lost = [p for p in test_evidence.get("sim_to_us", []) if p["delivered"] == 0 and p["datagrams"] >= self.min_datagrams]
        if deaf and lost:
            return Matched(f"{deaf[0]['qlog']} received nothing; the simulator delivered 0 of {lost[0]['datagrams']} datagrams to port {lost[0]['port']}")
        return NotMatched()


class SimLostEveryDatagramFromThePeer:
    """The simulator corrupted or dropped every one of at least min_datagrams datagrams one peer port sent us, and no
    connection of ours is tied to that port in the captures: the connection never began on our side, so there was
    nothing for us to answer."""

    kind = "sim-lost-every-datagram-from-the-peer"

    def __init__(self, fields):
        self.min_datagrams = positive_int(self.kind, fields, "min_datagrams")

    def match(self, test_evidence, peer_role):
        ours = {c["wire"]["port"] for c in test_evidence.get("connections", []) if "wire" in c}
        for p in test_evidence.get("sim_from_peer", []):
            if p["delivered"] == 0 and p["datagrams"] >= self.min_datagrams and p["port"] not in ours:
                return Matched(f"the simulator delivered 0 of {p['datagrams']} datagrams from port {p['port']}; no connection of ours began there")
        return NotMatched()


class SimLostEveryDatagramToThePeer:
    """A connection of ours received the peer's handshake CRYPTO data but could not answer it (it sent no CRYPTO of
    its own: the ClientHello never arrived whole), and the simulator corrupted or dropped every one of at least
    min_datagrams datagrams we sent to one of the peer's ports, so our acknowledgements never told it what to
    re-send."""

    kind = "sim-lost-every-datagram-to-the-peer"

    def __init__(self, fields):
        self.min_datagrams = positive_int(self.kind, fields, "min_datagrams")

    def match(self, test_evidence, peer_role):
        stuck = [c for c in test_evidence.get("connections", []) if c["rx_initial_crypto"] > 0 and c["tx_crypto"] == 0]
        lost = [p for p in test_evidence.get("sim_to_peer", []) if p["delivered"] == 0 and p["datagrams"] >= self.min_datagrams]
        if stuck and lost:
            return Matched(f"{stuck[0]['qlog']} could not answer; the simulator delivered 0 of {lost[0]['datagrams']} of our datagrams to port {lost[0]['port']}")
        return NotMatched()


class PeerIdledOutWhileWeProbed:
    """The peer's own report says it gave up on requests after its idle timeout, while one connection of ours had
    answered, heard nothing more and probed at least min_probes times, and the simulator corrupted or dropped at
    least min_lost of the datagrams we sent on that same connection's port: every probe of ours that could have
    re-sent the answer was lost, and the peer, which sends nothing while it waits, had nothing to prompt us with
    before it idled out."""

    kind = "peer-idled-out-while-we-probed"

    def __init__(self, fields):
        if set(fields) != {"min_probes", "min_lost"}:
            raise ExpectationError(f"{self.kind} takes exactly min_probes and min_lost, got {sorted(fields)}")
        self.min_probes = positive_int(self.kind, {"min_probes": fields["min_probes"]}, "min_probes")
        self.min_lost = positive_int(self.kind, {"min_lost": fields["min_lost"]}, "min_lost")

    def match(self, test_evidence, peer_role):
        unanswered = test_evidence.get("peer_unanswered_requests", 0)
        lost = {p["port"]: p["datagrams"] - p["delivered"] for p in test_evidence.get("sim_to_peer", [])}
        for c in test_evidence.get("connections", []):
            if "wire" not in c or c["fin_sent_streams"] == 0 or c["tx_after_last_rx"] < self.min_probes:
                continue
            gone = lost.get(c["wire"]["port"], 0)
            if unanswered and gone >= self.min_lost:
                return Matched(
                    f"peer gave up on {unanswered} request(s) after its idle timeout; {c['qlog']} probed "
                    f"{c['tx_after_last_rx']} times; the simulator lost {gone} of our datagrams to its port {c['wire']['port']}"
                )
        return NotMatched()


class PeerServerHelloStoppedShort:
    """Our client's handshake never completed and ran on until the runner's time limit: the server sent the start of
    its ServerHello in Initial CRYPTO frames and then stopped short of the smallest TLS 1.3 ServerHello (90 bytes,
    x25519), so we never had Handshake keys and read none of its Handshake packets, while it kept acknowledging our
    Initial packets (at least min_acks of them, so our probes never went unanswered) without re-sending the rest."""

    kind = "peer-server-hello-stopped-short"

    def __init__(self, fields):
        self.min_acks = positive_int(self.kind, fields, "min_acks")

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            short = 0 < c.get("rx_initial_crypto_end", 0) < SMALLEST_SERVER_HELLO
            unread = c["rx_handshake_crypto"] == 0 and c["rx_handshake_acks"] == 0
            if short and unread and qlog_whole(c) and not c["local_closes"] and "close_reason" not in c and c["rx_initial_acks"] >= self.min_acks:
                return Matched(
                    f"{c['qlog']}: the ServerHello stopped at byte {c['rx_initial_crypto_end']}; "
                    f"{c['rx_initial_acks']} Initial acknowledgements, no close"
                )
        return NotMatched()


class PeerNeverAckedEarlyRequest:
    """Our client sent its request before the server's HANDSHAKE_DONE arrived, and in at least min_copies copies the
    server never acknowledged it, then fell silent for at least silence_s seconds with it still in flight: the
    server did not keep the 1-RTT packets that arrived before its handshake completed (RFC 9001 §5.7 lets it buffer
    them), and none of our retransmissions reached it before it idled out."""

    kind = "peer-never-acked-early-request"

    def __init__(self, fields):
        if set(fields) != {"min_copies", "silence_s"}:
            raise ExpectationError(f"{self.kind} takes exactly min_copies and silence_s, got {sorted(fields)}")
        self.min_copies = positive_int(self.kind, {"min_copies": fields["min_copies"]}, "min_copies")
        self.silence_ms = positive_int(self.kind, {"silence_s": fields["silence_s"]}, "silence_s") * 1000

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            facts = ("handshake_done_rx_ms", "first_stream_tx_ms", "last_rx_ms", "end_ms")
            if not qlog_whole(c) or any(f not in c for f in facts) or "first_stream_ack_ms" in c:
                continue
            early = c["handshake_done_rx_ms"] - c["first_stream_tx_ms"]
            silent = c["end_ms"] - c["last_rx_ms"]
            in_flight = c["bytes_in_flight_at_end"] > 0
            if early > 0 and in_flight and c.get("max_stream_copies", 0) >= self.min_copies and silent >= self.silence_ms:
                return Matched(
                    f"{c['qlog']}: our request went out {early:.0f} ms before the peer's HANDSHAKE_DONE; "
                    f"{c['max_stream_copies']} copies, none acknowledged; the peer was silent {silent / 1000:.1f} s"
                )
        return NotMatched()


class PeerGaveUpWhileWeWereAmplificationLimited:
    """Our server heard nothing after the client's first datagram (quiche's qlog starts after it), had sent its
    three-times budget (RFC 9000 §8.1: at least 3 x 1200 bytes in flight), and its loss timer then expired with
    nothing it was allowed to send, while the simulator's drop list dropped at least min_dropped of the client's
    datagrams: the client gave up before a datagram of its own got through to lift the limit."""

    kind = "peer-gave-up-while-we-were-amplification-limited"

    def __init__(self, fields):
        self.min_dropped = positive_int(self.kind, fields, "min_dropped")

    def match(self, test_evidence, peer_role):
        dropped = test_evidence.get("sim_droplist_from_peer", 0)
        if dropped < self.min_dropped:
            return NotMatched()
        for c in test_evidence.get("connections", []):
            budget = c["bytes_in_flight_at_end"] >= AMPLIFICATION_FACTOR * MIN_INITIAL_DATAGRAM
            if qlog_whole(c) and c["rx_packets"] == 0 and budget and c.get("pto_expiries_after_last_tx", 0) > 0:
                return Matched(
                    f"{c['qlog']}: {c['bytes_in_flight_at_end']} bytes in flight on the client's first datagram alone, "
                    f"{c['pto_expiries_after_last_tx']} PTO expiries with nothing sent; the simulator dropped "
                    f"{dropped} of the client's datagrams"
                )
        return NotMatched()


class PeerLeftADownloadEmpty:
    """The peer's client exited 0 although the runner found a download it wrote empty, while our server answered
    a request on every connection: the client reported success for a file it never received."""

    kind = "peer-left-a-download-empty"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        empty = test_evidence.get("runner", {}).get("empty_downloads", 0)
        connections = test_evidence.get("connections", [])
        answered = bool(connections) and all(c["fin_sent_streams"] > 0 for c in connections)
        if empty and answered and test_evidence.get("exits", {}).get(peer_role) == 0:
            return Matched(f"peer {peer_role} exited 0 with {empty} empty download(s); we answered on all {len(connections)} connections")
        return NotMatched()


class PeerLeftADownloadEmptyOnAConnectionTheSimCut:
    """The peer's client exited 0 although the runner found downloads empty, exactly as many as our connections that
    heard only the peer's first Initial: we answered its ClientHello, read every packet of its that reached us, and the
    simulator delivered none of the at least min_lost datagrams the peer sent after that one; on every other connection
    we answered a request. The peer reported success for files whose connections never got past its first packet."""

    kind = "peer-left-a-download-empty-on-a-connection-the-sim-cut"

    def __init__(self, fields):
        self.min_lost = positive_int(self.kind, fields, "min_lost")

    def cut(self, c):
        wire = c.get("wire")
        return (
            wire is not None and c["fin_sent_streams"] == 0 and c["rx_packets"] == 1 and c["rx_initial_crypto"] > 0
            and c["tx_crypto"] > 0 and wire["peer_packets_unread"] == 0
            and wire["peer_sent_after_last_rx"] >= self.min_lost and wire["peer_delivered_after_last_rx"] == 0
        )

    def match(self, test_evidence, peer_role):
        empty = test_evidence.get("runner", {}).get("empty_downloads", 0)
        if peer_role != "client" or not empty or test_evidence.get("exits", {}).get(peer_role) != 0:
            return NotMatched()
        connections = test_evidence.get("connections", [])
        cut = [c for c in connections if self.cut(c)]
        if len(cut) == empty and all(c["fin_sent_streams"] > 0 for c in connections if c not in cut):
            return Matched(
                f"peer {peer_role} exited 0 with {empty} empty download(s); the simulator delivered none of "
                f"{', '.join(str(c['wire']['peer_sent_after_last_rx']) for c in cut)} datagram(s) the peer sent after its "
                f"first Initial on {', '.join(c.get('qlog', '?') for c in cut)}; we answered on the other {len(connections) - len(cut)}"
            )
        return NotMatched()


class PeerHandshakeTimedOutHearingNothing:
    """The peer's client exited 0 while the runner found downloads missing, exactly as many as our connections on which
    the lsquic client's own log shows its handshake timer expiring with no packet received, while we had read its
    ClientHello and answered it, sent it at least min_sent datagrams, read every packet of its that reached us and
    probed on time carrying every space: nothing of ours reached it before it gave up, and it dropped those files
    and reported success."""

    kind = "peer-handshake-timed-out-hearing-nothing"

    def __init__(self, fields):
        self.min_sent = positive_int(self.kind, fields, "min_sent")

    def match(self, test_evidence, peer_role):
        missing = test_evidence.get("runner", {}).get("missing_downloads", 0)
        if peer_role != "client" or not missing or test_evidence.get("exits", {}).get(peer_role) != 0:
            return NotMatched()
        unheard = [
            c for c in test_evidence.get("connections", [])
            if any(t["received"] == 0 for t in c.get("peer_handshake_timeouts", []))
            and "wire" in c and c["wire"]["ours_sent"] >= self.min_sent and c["wire"]["peer_packets_unread"] == 0
            and c["rx_initial_crypto"] > 0 and c["tx_crypto"] > 0 and "first_request_ms" not in c
            and c["late_probes"] == 0 and c["probes_missing_a_space"] == 0
        ]
        if len(unheard) == missing:
            return Matched(
                f"{missing} download(s) missing; the peer's handshake timer expired with no packet received on "
                f"{', '.join(c['qlog'] for c in unheard)}, where we sent {', '.join(str(c['wire']['ours_sent']) for c in unheard)} datagram(s), every probe on time"
            )
        return NotMatched()


class PeerLeftARequestUnfinished:
    """The peer's own report says it gave up on requests after its idle timeout, and on every connection of ours the
    requests that never got an answer are exactly the streams the peer opened and began but never finished (data
    arrived, no FIN, no reset) while every request that did arrive whole was answered: the peer wrote a partial
    request, a short write it never resumed, so there was nothing complete for us to answer. What arrived of each
    unfinished stream is a nonempty prefix, shorter than every request line the runner reports it left empty (`GET
    /<file>` and a CRLF, the stock quiche client's HTTP/0.9 request). The runner compares the downloads in turn and stops
    at the first wrong one (`_check_files`), so it names at least one empty download and never more than were cut.

    The runner compares the downloads only when a container's exit with code 0 is in the output. This client exits 254, so
    it does so only if our server's exit was printed before the containers were taken down. Where it did not, no download
    is named, and each cut is held to the line the client's own log says it wrote on that stream."""

    kind = "peer-left-a-request-unfinished"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        if peer_role != "client":
            return NotMatched()
        unanswered = test_evidence.get("peer_unanswered_requests", 0)
        connections = test_evidence.get("connections", [])
        unfinished = [c.get("peer_unfinished_streams", 0) for c in connections]
        accounted = bool(connections) and all(
            n > 0 and qlog_whole(c) and not c["local_closes"] and c["fin_sent_streams"] + n == c["peer_bidi_streams_opened"]
            for c, n in zip(connections, unfinished)
        )
        files = test_evidence.get("runner", {}).get("empty_download_files", [])
        cuts = [b for c in connections for b in c.get("peer_unfinished_stream_bytes", [])]
        exits = test_evidence.get("exits", {})
        if files or not exits.get(peer_role) or 0 in exits.values():
            shortest = min((len(f"GET /{name}\r\n") for name in files), default=0)
            prefixes = 1 <= len(files) <= unanswered == len(cuts) and all(0 < b < shortest for b in cuts)
        else:
            written = [r for c in connections for r in c.get("peer_unfinished_requests", [])]
            shortest = min((r["line"] for r in written), default=0)
            prefixes = unanswered == len(cuts) == len(written) and all(0 < r["bytes"] < r["line"] for r in written)
        if unanswered and accounted and prefixes:
            return Matched(
                f"peer gave up on {unanswered} request(s) after its idle timeout; we answered the {connections[0]['fin_sent_streams']} "
                f"that arrived whole and {unfinished[0]} more arrived without a FIN, as {', '.join(map(str, cuts))} byte(s) of a request "
                f"line of at least {shortest}"
            )
        return NotMatched()


class PeerOldPathDataNeverResent:
    """The runner's rebinding test timed out with our client still running, and the response stream we received to its
    FIN lacks byte ranges: the peer's own qlog shows every packet that carried them was sent once, before the
    PATH_CHALLENGE the peer sent when it saw our address change, none of those packets reached us or was
    acknowledged by us, and no packet numbered above that challenge carries the bytes again. The simulator dropped
    the datagrams addressed to the old address (its NAT forgot the binding), and the peer never retransmitted them
    (stock quiche loses the loss detection of packets sent to an address the peer has left, DitchOoM/socket#393).
    We answered every challenge that reached us on the wire."""

    kind = "peer-old-path-data-never-resent"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        runner = test_evidence.get("runner", {})
        if peer_role != "server" or "client" in test_evidence.get("exits", {}) or not runner.get("time_limit_s"):
            return NotMatched()
        if not runner.get("sim_rebindings") or not runner.get("sim_old_binding_drops"):
            return NotMatched()
        wire = test_evidence.get("wire_path_frames")
        for c in test_evidence.get("connections", []):
            gaps = c.get("rx_stream_gaps", [])
            answered = (
                set(wire["challenges_reached_us"]) <= set(wire["our_responses"])
                if wire is not None
                else c["path_challenges_rx"] == c["path_responses_tx"]
            )
            explained = bool(gaps) and all(
                "peer_sends" in g
                and g["peer_sends"] > 0
                and g["peer_sends_we_received_or_acked"] == 0
                and g["challenge_after_first_send"]
                and g["peer_sends_after_that_challenge"] == 0
                for g in gaps
            )
            if explained and answered and c["our_streams_unfinished"] == 0 and not c["local_closes"]:
                lost = sum(g["range"][1] - g["range"][0] for g in gaps)
                return Matched(
                    f"{c['qlog']}: the response lacks {len(gaps)} range(s), {lost} bytes, each sent only before the peer's challenge "
                    f"and never again, in {sum(g['peer_sends'] for g in gaps)} packets none of which reached us; the simulator "
                    f"dropped {runner['sim_old_binding_drops']} datagram(s) to an address it had moved us from; we answered every challenge"
                )
        return NotMatched()


class PeerClosedOnAnAddressWeHadLeft:
    """Our client's rebinding test ended with our idle timeout, and the peer server's own records say why nothing came:
    its log shows InvalidState, and no other error, for one of our packets, which quiche answers with a PROTOCOL_VIOLATION close, and
    its qlog shows exactly that one close; the peer's last datagram went to an address earlier than the newest one it
    had reached us on, one the simulator had stopped mapping (it dropped datagrams there), so the close never arrived
    and the peer, having dropped the connection, answered none of our later packets. We answered every challenge that
    reached us on the wire, our probes after our last receipt came on time, and nothing the peer sent after it reached
    us. The stock quiche server gives the connection up on a path state of its own after a rebinding that reuses our
    connection id (its log: the new path "failed validation" on a matching PATH_RESPONSE, then InvalidState)."""

    kind = "peer-closed-on-an-address-we-had-left"

    def __init__(self, fields):
        self.ending = Ending(self.kind, fields)

    def match(self, test_evidence, peer_role):
        runner = test_evidence.get("runner", {})
        if peer_role != "server" or test_evidence.get("exits", {}).get("client") != 1:
            return NotMatched()
        if not runner.get("sim_rebindings") or not runner.get("sim_old_binding_drops"):
            return NotMatched()
        failures, closes = test_evidence.get("peer_recv_failures", []), test_evidence.get("peer_sent_closes", [])
        destinations, wire = test_evidence.get("peer_new_destinations", []), test_evidence.get("wire_path_frames")
        if failures != [{"error": PEER_PATH_STATE_ERROR}]:
            return NotMatched()
        if closes != [{"code": PROTOCOL_VIOLATION, "space": TRANSPORT_SPACE}]:
            return NotMatched()
        if not destinations or destinations[-1]["last_to"] or not destinations[-1]["first_delivered"]:
            return NotMatched()
        if wire is None or not set(wire["challenges_reached_us"]) <= set(wire["our_responses"]):
            return NotMatched()
        for c in test_evidence.get("connections", []):
            probed = c["tx_after_last_rx"] > 0 and c["late_probes"] == 0 and c["probes_missing_a_space"] == 0
            if not (failed_here(c, peer_role) and probed and not c["peer_closes"] and nothing_reached_us_unread(c)):
                continue
            if c["wire"]["peer_sent_after_last_rx"] > 0 and self.ending.ended(c):
                return Matched(
                    f"{c['qlog']}: the peer's log shows {failures[0]['error']} while processing a packet of ours and its qlog one "
                    f"close, code {closes[0]['code']}; its last datagram went to an address other than {destinations[-1]['to']}, "
                    f"which it had reached us on; {c['tx_after_last_rx']} packet(s) of ours after our last receipt, every probe on "
                    f"time, none answered; ended: {self.ending.ended_by.value}"
                )
        return NotMatched()


class PeerNoSpareClientIdForNewPath:
    """The peer server's own log says it had no client connection id for a new path (a second rebinding), our client
    exited 1 after the peer answered with a stateless reset bearing a token it had given us, or after our idle timeout
    (the peer sent nothing more while every probe of ours went out on time), and we had given the
    peer every connection id its active_connection_id_limit allows (limit - 1 NEW_CONNECTION_IDs after the one in the
    handshake) while it retired none of ours (RFC 9000 section 5.1.2: the endpoint that stops using an id retires it)
    and answered no PATH_CHALLENGE of ours: it used up its one spare id on the first move and never gave a slot back."""

    kind = "peer-no-spare-client-id-for-new-path"
    # The interop client's idle timeout.
    IDLE_S = 30

    def __init__(self, fields):
        no_fields(self.kind, fields)
        self.idle = Ending(self.kind, {"ended_by": EndedBy.OUR_IDLE_TIMEOUT.value, "idle_s": self.IDLE_S})

    def silent_until_our_idle_timeout(self, c):
        probed = c["tx_after_last_rx"] > 0 and c["late_probes"] == 0 and c["probes_missing_a_space"] == 0
        silent = c["wire"]["peer_sent_after_last_rx"] == 0 and not c["peer_closes"] and nothing_reached_us_unread(c)
        return probed and silent and self.idle.ended(c)

    def match(self, test_evidence, peer_role):
        runner = test_evidence.get("runner", {})
        if peer_role != "server" or not runner.get("peer_no_client_id_for_new_path") or test_evidence.get("exits", {}).get("client") != 1:
            return NotMatched()
        for c in test_evidence.get("connections", []):
            limit = c.get("remote_active_connection_id_limit", 0)
            gave_all = limit >= 2 and c.get("new_connection_ids_tx", 0) == limit - 1
            reset = c.get("peer_stateless_resets", {}).get("datagrams", 0) > 0
            kept_all = c.get("peer_retired_connection_ids", 1) == 0 and c["path_challenges_rx"] == c["path_responses_tx"]
            if gave_all and kept_all and (reset or self.silent_until_our_idle_timeout(c)):
                ending = "ended the connection with a stateless reset" if reset else "sent nothing more until our idle timeout"
                return Matched(
                    f"{c['qlog']}: the server logged no client id for a new path; its limit is {limit} and we issued {limit - 1}, "
                    f"it retired none, and it {ending}"
                )
        return NotMatched()


class PeerPathValidationExpiredBeforeOurNextMove(PeerNoSpareClientIdForNewPath):
    """The same nginx defect as peer-no-spare-client-id-for-new-path, in the order where nginx's own timer wins the race:
    it took the first move (one spare id), sent its PATH_CHALLENGE to the OLD address and never validated the new one
    (nothing it sent there reached an answer of ours), and ngx_quic_expire_path_validation closed the connection after
    its three tries (1 + 2 + 4 s) from the first datagram it sent to the new address. Our probe from the second moved
    address (the simulator moves us 5 s after the first, our probe backs off 2 s more) arrives right at that 7 s:
    before it, nginx logs 'no available client ids' and resets (the other signature); at or after it the connection is
    already gone, nothing is logged, and the same stateless reset bearing the token of our id 0 answers. The signature
    needs the reset at least 7 s after the peer's first datagram to the first new address."""

    kind = "peer-path-validation-expired-before-our-next-move"
    # ngx_quic_expire_path_validation: tries after 1, 2 and 4 s.
    EXPIRY_S = 7.0

    def match(self, test_evidence, peer_role):
        destinations = test_evidence.get("peer_new_destinations", [])
        if peer_role != "server" or test_evidence.get("exits", {}).get("client") != 1 or len(destinations) < 2:
            return NotMatched()
        if not destinations[-1]["last_to"] or destinations[0].get("reset_after_s", 0) < self.EXPIRY_S:
            return NotMatched()
        wire = test_evidence.get("wire_path_frames")
        if wire is None or not set(wire["challenges_reached_us"]) <= set(wire["our_responses"]):
            return NotMatched()
        for c in test_evidence.get("connections", []):
            limit = c.get("remote_active_connection_id_limit", 0)
            gave_all = limit >= 2 and c.get("new_connection_ids_tx", 0) == limit - 1
            reset = c.get("peer_stateless_resets", {}).get("datagrams", 0) > 0
            kept_all = c.get("peer_retired_connection_ids", 1) == 0 and c["path_challenges_rx"] == c["path_responses_tx"]
            if gave_all and kept_all and reset:
                return Matched(
                    f"{c['qlog']}: the peer sent its first datagram to {destinations[0]['to']} and reset the connection "
                    f"{destinations[0]['reset_after_s']} s later, after its {self.EXPIRY_S:g} s of path validation tries; its limit is "
                    f"{limit} and we issued {limit - 1}, it retired none, and the challenges that reached us were answered"
                )
        return NotMatched()


class PeerReboundBeforeOurHandshakeEnded:
    """The peer client's address changed before our handshake with it was confirmed: the simulator moved it at least
    once, the datagrams that reached our side came from two or more addresses, our qlog never sends HANDSHAKE_DONE
    and we sent every datagram to the address its first came from. RFC 9000 section 9 relies on a stable address
    during the handshake, and before it is confirmed our server answers only the first address, within 3x what it
    received there (section 8.1; quic-go's server does the same, ngtcp2's drops the packet)."""

    kind = "peer-rebound-before-our-handshake-ended"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        if peer_role != "client" or not test_evidence.get("runner", {}).get("sim_rebindings"):
            return NotMatched()
        sources, destinations = test_evidence.get("peer_source_addresses", []), test_evidence.get("our_destinations", [])
        connections = test_evidence.get("connections", [])
        if len(sources) < 2 or destinations != sources[:1] or not connections:
            return NotMatched()
        if any("handshake_done_sent_ms" in c or any(close["code"] != 0 for close in c["local_closes"]) for c in connections):
            return NotMatched()
        return Matched(
            f"the client's datagrams came from {len(sources)} addresses ({sources[0]} first); we never sent HANDSHAKE_DONE and "
            f"answered only {destinations[0]}"
        )


class PeerServerStayedAtTheAddressWeLeftDuringTheHandshake:
    """The simulator moved our client before the peer server had finished the handshake, and the server went on sending to
    the address we had left: we had its first flight (Handshake keys, its CRYPTO) and sent ours, repeatedly, and it
    reached the server's side from the new address; the server acknowledged none of it, never sent HANDSHAKE_DONE, sent
    more datagrams of which none arrived (the simulator dropped them at the old binding), and never sent one to a new
    address. The mirror of peer-rebound-before-our-handshake-ended: RFC 9000 section 9 relies on a stable address during
    the handshake. A server that answers the new address, or an end of ours with an error, is no match."""

    kind = "peer-stayed-at-the-address-we-left-during-the-handshake"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        runner, connections = test_evidence.get("runner", {}), test_evidence.get("connections", [])
        if peer_role != "server" or not runner.get("sim_rebindings") or not runner.get("sim_old_binding_drops"):
            return NotMatched()
        if test_evidence.get("peer_new_destinations") or not connections:
            return NotMatched()
        for c in connections:
            wire = c.get("wire", {})
            unfinished = "handshake_done_rx_ms" not in c and c.get("rx_handshake_acks", 1) == 0 and c.get("rx_handshake_crypto", 0) > 0
            we_went_on = c.get("tx_after_last_rx", 0) > 0 and c.get("tx_crypto", 0) > 1 and not c["local_closes"] and not c.get("peer_closes")
            sent_past_us = wire.get("peer_sent_after_last_rx", 0) > 0 and wire.get("peer_delivered_after_last_rx", 1) == 0
            if not (unfinished and we_went_on and sent_past_us):
                return NotMatched()
        c = connections[0]
        return Matched(
            f"{c['qlog']}: the server never acknowledged our Handshake packets; after the move it sent "
            f"{c['wire']['peer_sent_after_last_rx']} more datagrams, none to a new address and none delivered"
        )


class PeerRequestNeverArrived:
    """A connection whose handshake our server confirmed (HANDSHAKE_DONE sent), on which the peer kept sending
    packets, but no request ever arrived: not one stream of the peer's was opened on it, and the simulator lost
    at least one of the datagrams the peer sent from that connection's port, so the request, sent more than once,
    was among those lost. A stream we received and did not answer, or a path that lost nothing, is no match."""

    kind = "peer-request-never-arrived"

    def __init__(self, fields):
        self.min_packets = positive_int(self.kind, fields, "min_packets")

    def match(self, test_evidence, peer_role):
        lost = {p["port"]: p["datagrams"] - p["delivered"] for p in test_evidence.get("sim_from_peer", [])}
        for c in test_evidence.get("connections", []):
            confirmed = "handshake_done_sent_ms" in c
            nothing_opened = c["fin_sent_streams"] == 0 and c["peer_bidi_streams_opened"] == 0 and c.get("peer_unfinished_streams", 0) == 0
            lost_here = lost.get(c.get("wire", {}).get("port"), 0)
            if confirmed and "first_request_ms" not in c and nothing_opened and c["rx_packets"] >= self.min_packets and lost_here > 0:
                return Matched(
                    f"{c['qlog']}: {c['rx_packets']} packets from the peer after our HANDSHAKE_DONE, no stream opened, no request; "
                    f"the simulator lost {lost_here} of the datagrams from port {c['wire']['port']}"
                )
        return NotMatched()


class PeerHandshakePacketsNeverArrived:
    """Our endpoint sent its handshake CRYPTO data more than once and reached its handshake timeout without one
    Handshake-space packet from the peer arriving, while the simulator corrupted or dropped at least min_lost of
    the datagrams one peer port sent us: every Handshake packet the peer sent was lost."""

    kind = "peer-handshake-packets-never-arrived"

    def __init__(self, fields):
        self.min_lost = positive_int(self.kind, fields, "min_lost")

    def match(self, test_evidence, peer_role):
        lost = [p for p in test_evidence.get("sim_from_peer", []) if p["datagrams"] - p["delivered"] >= self.min_lost]
        for c in test_evidence.get("connections", []):
            unanswered = c["rx_handshake_crypto"] == 0 and c["rx_handshake_acks"] == 0
            if c.get("close_reason") == NOT_ESTABLISHED and c["tx_crypto"] > 1 and unanswered and lost:
                gone = lost[0]["datagrams"] - lost[0]["delivered"]
                return Matched(f"{c['qlog']}: no Handshake packet arrived; the simulator lost {gone} of {lost[0]['datagrams']} datagrams from port {lost[0]['port']}")
        return NotMatched()


class PeerGoneWhileWeProbed:
    """Our endpoint had data in flight and sent at least min_probes packets over at least silence_s seconds after
    the last packet it received, and none was answered: the peer had already given the connection up."""

    kind = "peer-gone-while-we-probed"

    def __init__(self, fields):
        if set(fields) != {"min_probes", "silence_s"}:
            raise ExpectationError(f"{self.kind} takes exactly min_probes and silence_s, got {sorted(fields)}")
        self.min_probes = positive_int(self.kind, {"min_probes": fields["min_probes"]}, "min_probes")
        self.silence_ms = positive_int(self.kind, {"silence_s": fields["silence_s"]}, "silence_s") * 1000

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            if not qlog_whole(c) or "last_rx_ms" not in c or "end_ms" not in c or c["bytes_in_flight_at_end"] == 0:
                continue
            silent = c["end_ms"] - c["last_rx_ms"]
            if silent >= self.silence_ms and c["tx_after_last_rx"] >= self.min_probes:
                return Matched(f"{c['qlog']}: {c['tx_after_last_rx']} packets sent over {silent / 1000:.1f} s after the peer's last, none answered")
        return NotMatched()


class PeerClientHelloNeverCompleted:
    """Our server received part of a ClientHello and never the rest, so it could send no CRYPTO of its own, while
    the simulator corrupted or dropped at least min_lost of the datagrams one client port sent us."""

    kind = "peer-client-hello-never-completed"

    def __init__(self, fields):
        self.min_lost = positive_int(self.kind, fields, "min_lost")

    def match(self, test_evidence, peer_role):
        lost = [p for p in test_evidence.get("sim_from_peer", []) if p["datagrams"] - p["delivered"] >= self.min_lost]
        for c in test_evidence.get("connections", []):
            if c["rx_initial_crypto"] > 0 and c["tx_crypto"] == 0 and c["fin_sent_streams"] == 0 and lost:
                gone = lost[0]["datagrams"] - lost[0]["delivered"]
                return Matched(f"{c['qlog']}: the ClientHello never completed; the simulator lost {gone} of {lost[0]['datagrams']} datagrams from port {lost[0]['port']}")
        return NotMatched()


class PeerClientHelloOnlyInItsOpeningPacket:
    """Our server acknowledged the Initial packet that opened the connection, which its qlog does not record, and
    no later Initial carried CRYPTO: whatever of the ClientHello arrived came in that one packet, the rest never
    did, so the server sent no CRYPTO of its own, heard nothing in the Handshake space and closed without an error,
    while the simulator corrupted or dropped at least min_lost of the datagrams one client port sent us."""

    kind = "peer-client-hello-only-in-its-opening-packet"

    def __init__(self, fields):
        self.min_lost = positive_int(self.kind, fields, "min_lost")

    def match(self, test_evidence, peer_role):
        lost = [p for p in test_evidence.get("sim_from_peer", []) if p["datagrams"] - p["delivered"] >= self.min_lost]
        for c in test_evidence.get("connections", []):
            opened_only = c.get("rx_initial_unlogged", 0) > 0 and c["rx_initial_crypto"] == 0
            unanswered = c["tx_crypto"] == 0 and c["rx_handshake_crypto"] == 0 and c["rx_handshake_acks"] == 0
            no_error = all(close["code"] == 0 for close in c["local_closes"])
            if opened_only and unanswered and no_error and c["fin_sent_streams"] == 0 and lost:
                gone = lost[0]["datagrams"] - lost[0]["delivered"]
                return Matched(
                    f"{c['qlog']}: no CRYPTO after the opening packet; the simulator lost {gone} of {lost[0]['datagrams']} datagrams from port {lost[0]['port']}"
                )
        return NotMatched()


class PeerServerHelloNeverReachedUs:
    """Our client's ClientHello reached the peer server, which acknowledged it, and no CRYPTO of the server's ever
    reached us in either space, while the simulator corrupted or dropped at least min_lost of the datagrams the server
    sent to that connection's port: the server's flight was lost on every copy it sent before our handshake ended."""

    kind = "peer-server-hello-never-reached-us"

    def __init__(self, fields):
        self.min_lost = positive_int(self.kind, fields, "min_lost")

    def match(self, test_evidence, peer_role):
        if peer_role != "server":
            return NotMatched()
        for c in test_evidence.get("connections", []):
            port = c.get("wire", {}).get("port")
            lost = [p for p in test_evidence.get("sim_to_us", []) if p["port"] == port and p["datagrams"] - p["delivered"] >= self.min_lost]
            heard = c["rx_initial_acks"] > 0 and c["tx_crypto"] > 0
            answered = c["rx_initial_crypto"] > 0 or c["rx_handshake_crypto"] > 0 or c["rx_handshake_acks"] > 0
            no_error = all(close["code"] == 0 for close in c["local_closes"])
            if heard and not answered and no_error and c["fin_sent_streams"] == 0 and lost:
                gone = lost[0]["datagrams"] - lost[0]["delivered"]
                return Matched(
                    f"{c['qlog']}: the server acknowledged our ClientHello and no CRYPTO of its own reached us; the simulator lost {gone} of {lost[0]['datagrams']} datagrams to port {port}"
                )
        return NotMatched()


class PeerServerDidNotChallengeNewPathFirst:
    """The runner failed a rebinding test because the peer server's first packet to our client's new address
    carried no PATH_CHALLENGE, while our client exited 0: the verdict is on the server's own packets."""

    kind = "peer-server-did-not-challenge-new-path-first"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        count = test_evidence.get("runner", {}).get("server_first_packets_without_path_challenge", 0)
        if peer_role == "server" and count and test_evidence.get("exits", {}).get("client") == 0:
            return Matched(f"runner: the server's first packet on {count} new path(s) had no PATH_CHALLENGE; our client exited 0")
        return NotMatched()


class PeerChallengeNeverReachedOurOpenConnection:
    """The runner failed a rebinding test because a PATH_CHALLENGE of the peer's got no PATH_RESPONSE, while our
    client finished every request, exited 0 and closed with NO_ERROR, and answered every challenge that reached the
    connection while it was open: the unanswered one was addressed to a connection we had already closed. Where the
    evidence has the decrypted captures, none of the unanswered was on our side of the link before our close left."""

    kind = "peer-challenge-never-reached-our-open-connection"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        unanswered = test_evidence.get("runner", {}).get("unanswered_path_challenges", 0)
        if peer_role != "server" or not unanswered or test_evidence.get("exits", {}).get("client") != 0:
            return NotMatched()
        if test_evidence.get("wire_path_frames", {}).get("open_and_unanswered"):
            return NotMatched()
        for c in test_evidence.get("connections", []):
            closed = bool(c["local_closes"]) and all(close["code"] == 0 for close in c["local_closes"])
            if closed and c["our_streams_unfinished"] == 0 and c["path_challenges_rx"] == c["path_responses_tx"]:
                return Matched(
                    f"{c['qlog']}: the runner saw {unanswered} PATH_CHALLENGE(s) without a response; we answered all "
                    f"{c['path_responses_tx']} that reached us and had closed with NO_ERROR, our client exited 0"
                )
        return NotMatched()


class PeerChallengeLostBeforeUs:
    """The runner failed a rebinding test only because a PATH_CHALLENGE of the peer's got no PATH_RESPONSE, while our
    client exited 0 with every download verified: the decrypted captures show each unanswered challenge on the peer's
    side of the link and never on ours (the simulator lost it), every challenge that did reach our side was answered
    from it, and the peer sent at least one challenge that reached us (it was validating paths, RFC 9000 §8.2)."""

    kind = "peer-challenge-lost-before-us"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        runner = test_evidence.get("runner", {})
        unanswered = runner.get("unanswered_path_challenge_data", [])
        frames = test_evidence.get("wire_path_frames")
        verified = runner.get("download_checks_passed", 0) > 0 and runner.get("download_checks_failed", 0) == 0
        if peer_role != "server" or not unanswered or frames is None or not verified:
            return NotMatched()
        if test_evidence.get("exits", {}).get("client") != 0:
            return NotMatched()
        sent, reached, answered = (set(frames[k]) for k in ("peer_sent_challenges", "challenges_reached_us", "our_responses"))
        lost = all(c in sent and c not in reached for c in unanswered)
        if lost and reached and reached <= answered:
            return Matched(
                f"the runner's unanswered challenge(s) {', '.join(unanswered)} are on the peer's side of the link and "
                f"never on ours; we answered all {len(reached)} challenge(s) that reached us; our client exited 0"
            )
        return NotMatched()


def lost_first_datagrams(test_evidence):
    """The new addresses the peer server's first datagram to (its PATH_CHALLENGE there) never reached us."""
    return [d["to"] for d in test_evidence.get("peer_new_destinations", []) if not d["first_delivered"]]


class PeerChallengeToNewAddressLost:
    """The runner failed a rebinding test because a PATH_CHALLENGE of the peer's got no PATH_RESPONSE, while our
    client exited 0 and answered every challenge that reached it; the server-side capture holds, for at least as many
    new addresses as there are unanswered challenges, the peer's first datagram there, and the client-side capture
    does not: the simulator lost it."""

    kind = "peer-challenge-to-new-address-lost"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        unanswered = test_evidence.get("runner", {}).get("unanswered_path_challenges", 0)
        if peer_role != "server" or not unanswered or test_evidence.get("exits", {}).get("client") != 0:
            return NotMatched()
        connections = test_evidence.get("connections", [])
        if not connections or any(c["path_challenges_rx"] != c["path_responses_tx"] for c in connections):
            return NotMatched()
        lost = lost_first_datagrams(test_evidence)
        if len(lost) < unanswered:
            return NotMatched()
        answered = sum(c["path_responses_tx"] for c in connections)
        return Matched(
            f"the peer's first datagram to {', '.join(lost)} never reached us; the runner saw {unanswered} PATH_CHALLENGE(s) "
            f"without a response, we answered all {answered} that reached us, our client exited 0"
        )


class PeerStayedOnOldPathAfterItsChallengeWasLost:
    """Our client's last move: the peer server's first datagram to our new port (its PATH_CHALLENGE) never reached us,
    its last datagram went to an earlier port, not the one our non-probing packets came from (RFC 9000 §9.3 has it
    send to the new address), and a connection of ours idled out (idle_s)."""

    kind = "peer-stayed-on-old-path-after-its-challenge-was-lost"

    def __init__(self, fields):
        self.idle_ms = positive_int(self.kind, fields, "idle_s") * 1000

    def match(self, test_evidence, peer_role):
        destinations = test_evidence.get("peer_new_destinations", [])
        if peer_role != "server" or not destinations:
            return NotMatched()
        moved_to = destinations[-1]
        if moved_to["first_delivered"] or moved_to["last_to"]:
            return NotMatched()
        for c in test_evidence.get("connections", []):
            if idled_out(c, self.idle_ms):
                return Matched(
                    f"the peer's first datagram to our last port {moved_to['to']} never reached us, it sent "
                    f"{moved_to['datagrams']} there and its last elsewhere; {c['qlog']} idled out"
                )
        return NotMatched()


class EndedBy(enum.Enum):
    """How a connection whose peer went missing ended: our idle timer expired (RFC 9000 §10.1), the peer's own
    report names the connection among those it gave up on (we then closed with the rest of the endpoint), the
    peer closed it with NO_ERROR (its own timeout; an error code would be a complaint about us), or the peer had
    dropped its state and answered us with a stateless reset bearing a token it gave the connection (RFC 9000
    §10.3), which ended it with no close of either side."""

    OUR_IDLE_TIMEOUT = "our-idle-timeout"
    PEER_GAVE_UP = "peer-gave-up"
    PEER_CLOSED = "peer-closed"
    PEER_RESET = "peer-reset"


def nothing_reached_us_unread(c):
    """The wire shows nothing of the peer's reached us unchanged after our last receipt, and every packet of its
    that reached us in a space we held keys for was read: we dropped nothing we should have processed."""
    return "wire" in c and c["wire"]["peer_delivered_after_last_rx"] == 0 and c["wire"]["peer_packets_unread"] == 0


def no_1rtt_key_window(c):
    """The wire facts hold the key windows of the connection (when each space's keys were in hand) and none is a 1-RTT one."""
    windows = c.get("wire", {}).get("key_windows")
    return windows is not None and "1RTT" not in windows


def failed_here(c, peer_role):
    """This connection is one that failed, not a sibling that finished: our client never established it or a
    request of ours never got a whole response; at our server no request ever arrived, or the peer's own report
    names it among those it gave up on. A client connection that never held 1-RTT keys never finished its handshake, whatever
    it was closed with: our own handshake deadline ends it with close code 0 and no reason."""
    if peer_role == "server":
        return (
            c.get("close_reason") == NOT_ESTABLISHED
            or (qlog_whole(c) and c["our_streams_unfinished"] > 0)
            or (qlog_whole(c) and no_1rtt_key_window(c))
        )
    return "first_request_ms" not in c or c.get("peer_gave_up_requests", 0) > 0


def answered_every_request(c):
    """Every request that reached us whole got our answer: the streams the peer opened are those we finished plus
    those it never finished itself."""
    return c["fin_sent_streams"] + c.get("peer_unfinished_streams", 0) >= c["peer_bidi_streams_opened"]


def heard_ms(c):
    """When our idle timer last restarted on a receipt (RFC 9000 §10.1): our last receipt, or the connection's start
    for one that never heard the peer."""
    return c.get("last_rx_ms", 0.0)


def idled_out(c, idle_ms):
    """We closed silently (no CONNECTION_CLOSE) no sooner than our idle timeout after we last heard the peer; a
    connection that never heard it counts only when the wire shows the peer sent to it."""
    sent_to_us = "last_rx_ms" in c or ("wire" in c and c["wire"]["peer_sent_after_last_rx"] > 0)
    return qlog_whole(c) and not c["local_closes"] and sent_to_us and "end_ms" in c and c["end_ms"] - heard_ms(c) >= idle_ms


class Ending:
    """How the failing connection ended, from a signature's fields: {"ended_by": "our-idle-timeout", "idle_s": n},
    {"ended_by": "peer-gave-up"}, {"ended_by": "peer-closed"} or {"ended_by": "peer-reset"}."""

    def __init__(self, kind, fields):
        try:
            self.ended_by = EndedBy(fields.get("ended_by"))
        except ValueError:
            raise ExpectationError(f"{kind}: ended_by is one of {[e.value for e in EndedBy]}, got {fields!r}") from None
        expected = {"ended_by", "idle_s"} if self.ended_by is EndedBy.OUR_IDLE_TIMEOUT else {"ended_by"}
        if set(fields) != expected:
            raise ExpectationError(f"{kind} with ended_by {self.ended_by.value} takes exactly {sorted(expected)}, got {sorted(fields)}")
        self.idle_ms = positive_int(kind, {"idle_s": fields["idle_s"]}, "idle_s") * 1000 if "idle_s" in fields else 0

    def ended(self, c):
        quiet_close = all(close["code"] == 0 for close in c["local_closes"])
        if self.ended_by is EndedBy.OUR_IDLE_TIMEOUT:
            return idled_out(c, self.idle_ms)
        if self.ended_by is EndedBy.PEER_CLOSED:
            return bool(c["peer_closes"]) and all(close["code"] == 0 for close in c["peer_closes"]) and qlog_whole(c) and not c["local_closes"]
        if self.ended_by is EndedBy.PEER_RESET:
            reset = c.get("peer_stateless_resets", {}).get("datagrams", 0) > 0
            return reset and qlog_whole(c) and not c["local_closes"] and not c["peer_closes"]
        return c.get("peer_gave_up_requests", 0) > 0 and quiet_close


class PeerResetAfterItsChallengeToOurLastPortWasLost:
    """Our client's last move: the peer server's first datagram to our new port (its PATH_CHALLENGE) never reached us,
    and the connection ended with the peer's stateless reset bearing a token it gave the connection, no close of either
    side: with our new address unvalidated, the peer dropped its state rather than fall back to an earlier path."""

    kind = "peer-reset-after-its-challenge-to-our-last-port-was-lost"

    def __init__(self, fields):
        no_fields(self.kind, fields)
        self.ending = Ending(self.kind, {"ended_by": EndedBy.PEER_RESET.value})

    def match(self, test_evidence, peer_role):
        destinations = test_evidence.get("peer_new_destinations", [])
        if peer_role != "server" or not destinations or destinations[-1]["first_delivered"]:
            return NotMatched()
        for c in test_evidence.get("connections", []):
            if self.ending.ended(c):
                return Matched(
                    f"the peer's first datagram to our last port {destinations[-1]['to']} never reached us; {c['qlog']} "
                    f"ended with its stateless reset bearing the token of its id(s) {c['peer_stateless_resets']['id_seqs']}"
                )
        return NotMatched()


class PeerMoveNeverReachedUs:
    """On one connection that failed (failed_here) everything of ours was acknowledged before any close of ours and
    the next move was the peer's (we are the server, or our client holds the HANDSHAKE_DONE, or the server
    acknowledged a Handshake packet of ours, which ends our client's anti-deadlock duty, RFC 9002 §6.2.2.1); nothing
    the peer sent after our last receipt reached us unchanged, every packet of its that did reach us was read, and
    the connection ended as ended_by says."""

    kind = "peer-move-never-reached-us"

    def __init__(self, fields):
        self.ending = Ending(self.kind, fields)

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            peers_move = peer_role == "client" or "handshake_done_rx_ms" in c or c["rx_handshake_acks"] > 0
            settled = c["bytes_in_flight_before_close"] == 0 and peers_move and failed_here(c, peer_role)
            if settled and nothing_reached_us_unread(c) and self.ending.ended(c):
                return Matched(
                    f"{c['qlog']}: everything of ours acknowledged, the next move the peer's; it sent "
                    f"{c['wire']['peer_sent_after_last_rx']} datagram(s) after our last receipt and none reached us; "
                    f"ended: {self.ending.ended_by.value} {(c['end_ms'] - heard_ms(c)) / 1000:.1f} s after it"
                )
        return NotMatched()


class PeerPacketsLostWhileWeProbedOnTime:
    """On one connection that failed (failed_here) we had answered every whole request that reached us, data of ours
    was still unacknowledged before any close of ours, and after our last receipt every probe of ours came within
    its PTO, doubled per expiry, and carried the unacknowledged CRYPTO or STREAM data of every packet number space
    that had some (RFC 9002 §6.2); nothing the peer sent after our last receipt reached us unchanged, every packet of
    its that did reach us was read, and the connection ended as ended_by says."""

    kind = "peer-packets-lost-while-we-probed-on-time"

    def __init__(self, fields):
        self.ending = Ending(self.kind, fields)

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            on_time = c["probes_missing_a_space"] == 0 and c["late_probes"] == 0
            owed = c["bytes_in_flight_before_close"] > 0 and failed_here(c, peer_role) and answered_every_request(c)
            if owed and on_time and nothing_reached_us_unread(c) and self.ending.ended(c):
                return Matched(
                    f"{c['qlog']}: {c['tx_after_last_rx']} packet(s) of ours after our last receipt, every probe on time "
                    f"and carrying every space's data; the peer sent {c['wire']['peer_sent_after_last_rx']} datagram(s) "
                    f"after it and none reached us; ended: {self.ending.ended_by.value}"
                )
        return NotMatched()


class PeerResentZeroRttItDeclaredLost:
    """The runner failed the peer's client for sending too much in 1-RTT packets (it re-sent its early request data
    there), and the client had declared its own 0-RTT STREAM data lost, on the connection it resumed, before the
    first acknowledgement of the application space reached it, while our server had received 0-RTT packets and
    dropped none: the data was not lost, the client's loss timer fired on a guessed RTT (RFC 9002 §6.2.2) before
    any ACK could arrive."""

    kind = "peer-resent-0rtt-it-declared-lost"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        if not test_evidence.get("runner", {}).get("one_rtt_overrun"):
            return NotMatched()
        resumed = [r for r in test_evidence.get("peer_resumed_connections", []) if r["lost_stream_before_first_ack"] > 0]
        connections = test_evidence.get("connections", [])
        received = sum(c.get("rx_0rtt_packets", 0) for c in connections)
        dropped = sum(c.get("dropped_0rtt_packets", 0) for c in connections)
        if resumed and received > 0 and dropped == 0:
            return Matched(
                f"the client declared {resumed[0]['lost_stream_before_first_ack']} STREAM tokens of its 0-RTT data lost "
                f"before any ACK; we received {received} 0-RTT packets and dropped none"
            )
        return NotMatched()


class PeerNeverAckedOurResentResponse:
    """The peer's client left downloads short (the runner's own check), and for EVERY short file the one connection our
    server printed a REQUEST for it on (exactly one session; the id is its qlog's name) sent every byte of a response of
    the file's size with its FIN, sent each byte nobody acknowledged (all of them from what the client held, `downloaded`,
    to the end) at least min_resends times again, with every probe on time, no reset, close or word of the peer, and
    idled out idle_s seconds after our last receipt: the client got only part of it and sent nothing. A short file
    that is not so explained, or has no or two serving connections, is no match."""

    kind = "peer-never-acked-our-resent-response"

    def __init__(self, fields):
        if set(fields) != {"min_resends", "idle_s"}:
            raise ExpectationError(f"{self.kind} takes exactly min_resends and idle_s, got {sorted(fields)}")
        self.min_resends = positive_int(self.kind, {"min_resends": fields["min_resends"]}, "min_resends")
        self.ending = Ending(self.kind, {"ended_by": EndedBy.OUR_IDLE_TIMEOUT.value, "idle_s": fields["idle_s"]})

    def explained(self, test_evidence, short):
        """What the one connection serving [short] shows, or None when it does not show this failure."""
        sessions = {r["session"] for r in test_evidence.get("requests_served", []) if r["path"] == short.get("file")}
        served = [c for c in test_evidence.get("connections", []) if any(s in c["qlog"] for s in sessions)]
        if len(sessions) != 1 or len(served) != 1 or not 0 < short["downloaded"] < short["expected"]:
            return None
        c = served[0]
        quiet = not c["peer_closes"] and not c["peer_resets"] and c["late_probes"] == 0 and c["probes_missing_a_space"] == 0
        streams = c.get("our_unacked_streams", [])
        if not (quiet and not any(s["reset_by_us"] for s in streams) and self.ending.ended(c)):
            return None
        for stream in streams:
            held_lost = [r for r in stream.get("unacked_ranges", []) if r[0] <= short["downloaded"] and r[1] >= stream["final_size"]]
            if (
                stream["sent_whole"]
                and stream["final_size"] == short["expected"]
                and held_lost
                and stream["min_sends_of_unacked"] >= 1 + self.min_resends
            ):
                return f"{c['qlog']}: {short['file']} {short['downloaded']} of {short['expected']} bytes, sent whole and {stream['min_sends_of_unacked'] - 1} times again, never acknowledged, idled out {(c['end_ms'] - heard_ms(c)) / 1000:.1f} s after our last receipt"
        return None

    def match(self, test_evidence, peer_role):
        shorts = test_evidence.get("runner", {}).get("short_downloads", [])
        if peer_role != "client" or not shorts or test_evidence.get("runner", {}).get("download_checks_failed", 0) != len(shorts):
            return NotMatched()
        shown = [self.explained(test_evidence, short) for short in shorts]
        if any(text is None for text in shown):
            return NotMatched()
        return Matched("; ".join(shown))


class PeerClientWasClosingWhenTheRunnerStopped:
    """The runner stopped the test at its time limit while every connection of ours that received a request had the
    peer's word that it was done (a NO_ERROR close, or the client's own log closing it after its responses), we had
    sent no close or reset and no probe later than its PTO, and the client was what was left waiting: each of its
    connections before the last was closed and the last had sent its CLOSE (which reached us) and not finished
    draining, so the time went to the client's closing period, not to an answer of ours."""

    kind = "peer-client-was-closing-when-the-runner-stopped"

    def __init__(self, fields):
        no_fields(self.kind, fields)

    def match(self, test_evidence, peer_role):
        limit = test_evidence.get("runner", {}).get("time_limit_s")
        theirs = test_evidence.get("peer_connections", [])
        asked = [c for c in test_evidence.get("connections", []) if "first_request_ms" in c]
        if peer_role != "client" or not limit or not theirs or not asked:
            return NotMatched()
        *earlier, last = theirs
        if not (all(p["close_sent"] and p["closed"] for p in earlier) and last["close_sent"] and not last["closed"]):
            return NotMatched()
        clean = lambda c: bool(c["peer_closes"]) and all(close["code"] == 0 for close in c["peer_closes"])
        for c in asked:
            ours_fine = not c["local_closes"] and not c["peer_resets"] and c["late_probes"] == 0 and c["probes_missing_a_space"] == 0
            if not (qlog_whole(c) and ours_fine and (clean(c) or c.get("peer_finished_connection") is True)):
                return NotMatched()
        if not any(c.get("wire", {}).get("port") == last["port"] and clean(c) for c in asked):
            return NotMatched()
        return Matched(
            f"runner stopped at {limit} s; {len(asked)} connection(s) of ours finished with the client, whose last "
            f"connection (port {last['port']}) had sent its CLOSE and was still draining"
        )


class AnyOf:
    """The cell has more than one proven failure; a failure must match one of the listed signatures (each a
    {"kind": ..., ...fields} of another kind)."""

    kind = "any-of"

    def __init__(self, fields):
        if set(fields) != {"signatures"} or not isinstance(fields["signatures"], list) or len(fields["signatures"]) < 2:
            raise ExpectationError(f"{self.kind} takes exactly signatures, a list of two or more, got {fields!r}")
        self.signatures = []
        for raw in fields["signatures"]:
            inner = dict(raw)
            kind = inner.pop("kind", "")
            if kind not in SIGNATURES or kind == self.kind:
                raise ExpectationError(f"{self.kind}: unknown or nested signature kind {kind!r}")
            self.signatures.append(SIGNATURES[kind](inner))

    def match(self, test_evidence, peer_role):
        for signature in self.signatures:
            result = signature.match(test_evidence, peer_role)
            if isinstance(result, Matched):
                return Matched(f"{signature.kind}: {result.shown}")
        return NotMatched()


class FrameEncodingErrorFromZeroLengthCidPeer:
    """Our endpoint closed with FRAME_ENCODING_ERROR on a connection whose peer uses a zero-length source
    connection id (its Initial's scil is 0). Such a peer has no connection ids to issue, so a NEW_CONNECTION_ID
    from it carries an invalid length (RFC 9000 §19.15); quiche's qlog does not record the frame it rejected."""

    kind = "frame-encoding-error-from-zero-length-cid-peer"

    def __init__(self, fields):
        if fields:
            raise ExpectationError(f"{self.kind} takes no fields, got {sorted(fields)}")

    def match(self, test_evidence, peer_role):
        for c in test_evidence.get("connections", []):
            closed = {"space": "transport", "code": FRAME_ENCODING_ERROR} in c["local_closes"]
            if closed and c.get("peer_source_cid_lengths") == [0]:
                return Matched("peer's source connection id is zero-length; we closed 0x7 (FRAME_ENCODING_ERROR)")
        return NotMatched()


# The results of a move our client let pass without opening a path, on what the peer told it: no probe is owed.
REFUSED_BEFORE_A_PROBE = ("PeerForbids", "NoSpareConnectionId")
MOVED = "Succeeded"


def move_never_probed(test_evidence):
    """Whether a move of ours was tried and not carried without the evidence showing a PATH_CHALLENGE sent for it: the peer
    was never asked, so nothing it did after is why (runs 52707101044 and 52736480309)."""
    moves = test_evidence.get("moves", [])
    if not moves:
        unmoved = [m["first_unmoved"] for m in test_evidence.get("migrations", []) if "first_unmoved" in m]
        return any(result not in REFUSED_BEFORE_A_PROBE for result in unmoved)
    tried = [m for m in moves if m["result"] != MOVED and m["result"] not in REFUSED_BEFORE_A_PROBE]
    return any(m.get("path_challenges_tx", 0) == 0 for m in tried)


def refusing_moves_never_probed(signature):
    """[signature], matching no run with a move of ours that hung or failed unprobed: ours, whatever else the peer did."""
    shown = signature.match

    def match(self, test_evidence, peer_role):
        return NotMatched() if move_never_probed(test_evidence) else shown(self, test_evidence, peer_role)

    signature.match = match
    return signature


SIGNATURES = {
    s.kind: refusing_moves_never_probed(s)
    for s in (
        PeerExceededStreamLimit,
        PeerChallengeLostBeforeUs,
        PeerProcessDied,
        MigrationRefusedPeerForbids,
        MigrationOutOfIdsPeerRetiredNothing,
        MigrationPeerRetiredUnasked,
        MigrationPeerNeverAnsweredPathChallenge,
        MigrationPeerKeptLeftPath,
        PeerResetPathItNeverValidated,
        FrameEncodingErrorFromZeroLengthCidPeer,
        PeerSilentUntilOurTimeout,
        PeerNeverResentServerHello,
        PeerAckedInitialsWithoutServerHello,
        PeerFinishedNeverArrived,
        PeerResetDuplicatedRequest,
        PeerBackendClosedIdleRequest,
        PeerCountedExtraHandshake,
        PeerUsedFewerConnections,
        RunnerTimeLimitWhileWeAnswered,
        PeerRequestArrivedLate,
        SimLostEveryDatagramToUs,
        SimLostEveryDatagramToThePeer,
        SimLostEveryDatagramFromThePeer,
        PeerLeftADownloadEmpty,
        PeerLeftADownloadEmptyOnAConnectionTheSimCut,
        PeerHandshakeTimedOutHearingNothing,
        PeerLeftARequestUnfinished,
        PeerOldPathDataNeverResent,
        PeerClosedOnAnAddressWeHadLeft,
        PeerNoSpareClientIdForNewPath,
        PeerPathValidationExpiredBeforeOurNextMove,
        PeerReboundBeforeOurHandshakeEnded,
        PeerServerStayedAtTheAddressWeLeftDuringTheHandshake,
        PeerRequestNeverArrived,
        PeerServerDidNotChallengeNewPathFirst,
        PeerChallengeNeverReachedOurOpenConnection,
        PeerChallengeToNewAddressLost,
        PeerStayedOnOldPathAfterItsChallengeWasLost,
        PeerResetAfterItsChallengeToOurLastPortWasLost,
        PeerHandshakePacketsNeverArrived,
        PeerGoneWhileWeProbed,
        PeerClientHelloNeverCompleted,
        PeerClientHelloOnlyInItsOpeningPacket,
        PeerServerHelloNeverReachedUs,
        PeerIdledOutWhileWeProbed,
        PeerServerHelloStoppedShort,
        PeerNeverAckedEarlyRequest,
        PeerGaveUpWhileWeWereAmplificationLimited,
        PeerMoveNeverReachedUs,
        PeerPacketsLostWhileWeProbedOnTime,
        PeerResentZeroRttItDeclaredLost,
        PeerNeverAckedOurResentResponse,
        PeerClientWasClosingWhenTheRunnerStopped,
        AnyOf,
    )
}


def signature_of(raw):
    fields = dict(raw)
    kind = fields.pop("kind", "")
    if kind not in SIGNATURES:
        raise ExpectationError(f"unknown signature kind {kind!r}; known: {sorted(SIGNATURES)}")
    return SIGNATURES[kind](fields)


class Reason:
    """Why a cell is a known failure or flaky; proven when it carries a signature. A flaky reason may also carry a
    pass signature: then a pass is accepted only when the evidence shows it."""

    def __init__(self, raw):
        self.pass_signature = None
        if isinstance(raw, str):
            self.why, self.signature = raw, None
            return
        if not isinstance(raw, dict) or set(raw) - {"pass-signature"} != {"why", "signature"}:
            raise ExpectationError(f"a reason is a string or {{why, signature[, pass-signature]}}, got {raw!r}")
        self.why, self.signature = raw["why"], signature_of(raw["signature"])
        if "pass-signature" in raw:
            self.pass_signature = signature_of(raw["pass-signature"])


def runner_results(path):
    """{test name: succeeded|failed|unsupported|skipped} from one runner JSON holding one client and one server."""
    with open(path) as f:
        r = json.load(f)
    names = {abbr: t["name"] for abbr, t in r.get("tests", {}).items()}
    out = {}
    for group in ("results", "measurements"):
        cells = r.get(group) or []
        if not cells:
            continue
        for entry in cells[0] or []:
            name = names.get(entry["abbr"], entry["abbr"])
            out[name] = entry.get("result") or "skipped"
    return out


def migration_outcome(summary_path):
    """The `active-migration` pseudo-test from the client's MIGRATION-SUMMARY line."""
    if not os.path.exists(summary_path):
        return "failed", "no MIGRATION-SUMMARY (the client did not finish the transfer)"
    with open(summary_path) as f:
        line = f.read().strip()
    if not line:
        return "failed", "no MIGRATION-SUMMARY (the client did not finish the transfer)"
    attempted = re.search(r"attempted=(\d+)", line)
    succeeded = re.search(r"succeeded=(\d+)", line)
    if attempted and succeeded and int(attempted.group(1)) > 0 and attempted.group(1) == succeeded.group(1):
        return "succeeded", line
    return "failed", line


def first_moves_outcome(result, line):
    """The `active-migration-first-six` pseudo-test, for a peer that cannot follow all moves: none of the first six failed."""
    consecutive = re.search(r"consecutive=(\d+)", line)
    if result == "failed" and consecutive and int(consecutive.group(1)) >= FIRST_MOVES:
        return "succeeded", line
    return result, line


def expectation(exp, direction, peer, test):
    """(kind, Reason) for one cell; the Reason of a pass, unsupported or absent cell has no signature."""
    value = exp.get(direction, {}).get(peer, {}).get(test)
    if value is None:
        return "absent", Reason("")
    if isinstance(value, str):
        return value, Reason("")
    (kind, raw), = value.items()
    reason = Reason(raw)
    if reason.pass_signature is not None and kind != "flaky":
        raise ExpectationError(f"{direction} {peer} {test}: only a flaky cell takes a pass-signature")
    return kind, reason


def peer_role(direction):
    return "client" if "our-server" in direction else "server"


def load_evidence(results_dir):
    """{(direction, peer): {test: evidence}} from every <direction>__<peer>.evidence.json."""
    out = {}
    for name in os.listdir(results_dir):
        if name.endswith(".evidence.json"):
            with open(os.path.join(results_dir, name)) as f:
                e = json.load(f)
            out[(e["direction"], e["peer"])] = e["tests"]
    return out


def cmd_retry(args):
    exp_path, direction, peer, results_path = args
    with open(exp_path) as f:
        exp = json.load(f)
    actual = runner_results(results_path)
    again = [t for t, r in actual.items() if r != "succeeded" and expectation(exp, direction, peer, t)[0] == "pass"]
    print(",".join(sorted(again)))
    return 0


def cmd_ran(args):
    (results_path,) = args
    actual = list(runner_results(results_path).values())
    if any(r != "skipped" for r in actual):
        return 0
    print(f"no test ran: {len(actual)} of {len(actual)} skipped")
    return 1


def retry_results(results_dir, direction, peer):
    """{test: result} of the one retry the cell's job ran, empty when it ran none."""
    path = os.path.join(results_dir, f"{direction}__{peer}.retry")
    return runner_results(path) if os.path.exists(path) else {}


def load_cells(results_dir, exp):
    """{(direction, peer, test): (result, detail)} with a passing retry turning a failure into 'retried'."""
    cells = {}
    for name in sorted(os.listdir(results_dir)):
        m = CELL_FILE.fullmatch(name)
        if not m:
            continue
        direction, peer = m.groups()
        first = runner_results(os.path.join(results_dir, name))
        retried = retry_results(results_dir, direction, peer)
        for test, result in first.items():
            if result == "failed" and retried.get(test) == "succeeded":
                cells[(direction, peer, test)] = ("retried", "failed once, passed on retry")
            else:
                cells[(direction, peer, test)] = (result, "")
        if direction.endswith("our-client-migrating"):
            moves = migration_outcome(os.path.join(results_dir, f"{direction}__{peer}.summary"))
            cells[(direction, peer, MIGRATION_TEST)] = moves
            if FIRST_MOVES_TEST in exp.get(direction, {}).get(peer, {}):
                cells[(direction, peer, FIRST_MOVES_TEST)] = first_moves_outcome(*moves)
    return cells


def failed_attempts(test_evidence, retry_result):
    """[(label, evidence)] for every attempt of a failed cell that failed: the first, and the retry when it failed too
    (its evidence is test_evidence["retry"], absent when the extractor was not given the retry's logs)."""
    attempts = [("attempt 1", test_evidence)]
    if retry_result == "failed":
        attempts.append(("attempt 2", (test_evidence or {}).get("retry")))
    return attempts


LEFT_OUT_PTOS = 3


def left_out(test_evidence):
    """Names a stream of ours that no probe re-sent through LEFT_OUT_PTOS PTOs, or "" when there is none (run 48196453543:
    old session tickets filled every probe)."""
    for c in test_evidence.get("connections", []):
        for s in c.get("our_unacked_streams", []):
            if s.get("ptos_that_left_it_out", 0) >= LEFT_OUT_PTOS and not s["reset_by_us"]:
                return f" ({c['qlog']}: {s['ptos_that_left_it_out']} PTOs re-sent nothing of stream {s['stream_id']})"
    return ""


def judge_failure(kind, reason, attempts, role):
    """(verdict, accepted, note) for a failed cell expected to fail (known-failure) or allowed to (flaky). Every
    failed attempt must show the signature: one that does not is a regression, however the others look."""
    if reason.signature is None:
        return f"{kind} (unproven)", True, reason.why
    shown = []
    for label, evidence in attempts:
        if evidence is None:
            what = f"evidence of {label}" if len(attempts) > 1 else "evidence"
            return "REGRESSION", False, f"no {what} to check the {reason.signature.kind} signature against"
        result = reason.signature.match(evidence, role)
        if not isinstance(result, Matched):
            which = f" in {label}" if len(attempts) > 1 else ""
            return "REGRESSION", False, f"failed{which}, but not as {reason.signature.kind}: {reason.why}{left_out(evidence)}"
        shown.append(result.shown)
    if len(attempts) == 1:
        return f"{kind} (signature)", True, shown[0]
    return f"{kind} (signature)", True, "; ".join(f"{label}: {text}" for (label, _), text in zip(attempts, shown))


class GateChecks:
    """The connection checks this gate already makes, handed to quic-interop-verdict.py so it judges with them and
    does not restate them."""

    qlog_whole = staticmethod(qlog_whole)
    failed_here = staticmethod(failed_here)
    answered_every_request = staticmethod(answered_every_request)


def random_loss_verdicts(test_evidence, retry_result, role):
    """[(attempt label, [verdict])] of every failed attempt of a test run under a scenario that loses or corrupts
    datagrams at random (the scenario the runner printed, in the evidence); None for any other test or no evidence.
    The verdicts are quic-interop-verdict.py's: OurFault and Unexplained block, ExplainedByLoss and PeerFault do not."""
    verdict = sibling("quic-interop-verdict")
    if test_evidence is None or test_evidence.get("runner", {}).get("scenario") not in verdict.RANDOM_SCENARIOS:
        return None
    return [(label, verdict.judge(evidence, role, GateChecks)) for label, evidence in failed_attempts(test_evidence, retry_result)]


def random_loss_outcome(attempts):
    """(verdict, accepted, note) for [attempts] from random_loss_verdicts: it blocks when any attempt's verdicts do."""
    blocked = any(any(v.blocks for v in vs) for _, vs in attempts)
    names = sorted({type(v).__name__ for _, vs in attempts for v in vs})
    note = "; ".join(f"{label}: " + " | ".join(describe_verdict(v) for v in vs) for label, vs in attempts)
    return ("REGRESSION" if blocked else "random loss: " + "+".join(names)), not blocked, note


def describe_verdict(v):
    return sibling("quic-interop-verdict").describe(v)


def judge_pass(reason, test_evidence, role):
    """(verdict, accepted, note) for a passed flaky cell whose reason carries a pass signature."""
    if test_evidence is None:
        return "REGRESSION", False, f"no evidence to check the {reason.pass_signature.kind} pass signature against"
    result = reason.pass_signature.match(test_evidence, role)
    if isinstance(result, Matched):
        return "flaky (pass signature)", True, result.shown
    return "REGRESSION", False, f"passed, but not as {reason.pass_signature.kind}: {reason.why}"


def judge_cell(kind, result):
    """(verdict, accepted) for one cell's expectation kind and actual result."""
    if kind == "absent":
        return "NEW", False
    if kind == "flaky":
        return "flaky", True
    if kind == "pass":
        if result == "succeeded":
            return "ok", True
        if result == "retried":
            return "passed on retry", True
        return "REGRESSION", False
    if kind == "unsupported":
        return ("ok", True) if result == "unsupported" else ("STALE", False)
    if kind == "known-failure":
        return ("ok", True) if result == "failed" else ("STALE", False)
    return f"bad expectation {kind!r}", False


def recorded(result, previous_kind, previous_raw):
    if result in ("succeeded", "retried"):
        return "pass"
    if result == "unsupported":
        return "unsupported"
    if previous_kind in ("known-failure", "flaky") and previous_raw:
        return {previous_kind: previous_raw}
    return {"known-failure": "TODO: root cause"}


def cell_symbol(verdict, accepted, result, kind):
    """One matrix cell: ❌ fails the gate, ⏭️ the peer does not support the test, ⚠️ accepted but not a plain pass
    (known failure, flaky, fingerprinted, passed on retry, stale), ✅ a plain pass."""
    if not accepted:
        return "❌"
    if result == "unsupported":
        return "⏭️"
    if result == "failed" or kind in ("known-failure", "flaky") or verdict != "ok":
        return "⚠️"
    return "✅"


def print_matrix(symbols):
    """A peer x test table per direction."""
    for direction in sorted({d for d, _, _ in symbols}):
        tests = sorted({t for d, _, t in symbols if d == direction})
        print(f"#### {direction}")
        print()
        print("| Peer | " + " | ".join(tests) + " |")
        print("| --- | " + " | ".join(":---:" for _ in tests) + " |")
        for peer in sorted({p for d, p, _ in symbols if d == direction}):
            print(f"| {peer} | " + " | ".join(symbols.get((direction, peer, t), "") for t in tests) + " |")
        print()


def cmd_judge(args):
    stale = "warn"
    record = ""
    positional = []
    for a in args:
        if a.startswith("--stale="):
            stale = a.split("=", 1)[1]
        elif a.startswith("--record="):
            record = a.split("=", 1)[1]
        else:
            positional.append(a)
    exp_path, results_dir = positional
    with open(exp_path) as f:
        exp = json.load(f)
    for direction, peers in exp.items():
        for peer, tests in peers.items():
            for test in tests:
                expectation(exp, direction, peer, test)  # raises ExpectationError on an entry it cannot judge
    cells = load_cells(results_dir, exp)
    evidence = load_evidence(results_dir)
    ran_rows = {(d, p) for d, p, _ in cells}

    rows = []
    symbols = {}
    loss_report = []
    failing = 0
    for (direction, peer, test), (result, detail) in sorted(cells.items()):
        kind, reason = expectation(exp, direction, peer, test)
        note = reason.why or detail
        # The active-migration pseudo-tests are judged on the transfer they ran in.
        ran = "transfer" if test in MIGRATION_TESTS else test
        test_evidence = evidence.get((direction, peer), {}).get(ran)
        loss = None
        if result in ("failed", "retried") and test not in MIGRATION_TESTS:
            retried_as = retry_results(results_dir, direction, peer).get(test) if result == "failed" else None
            loss = random_loss_verdicts(test_evidence, retried_as, peer_role(direction))
        if kind in ("known-failure", "flaky") and result == "failed":
            attempts = failed_attempts(test_evidence, retry_results(results_dir, direction, peer).get(test))
            verdict, accepted, note = judge_failure(kind, reason, attempts, peer_role(direction))
            if verdict == "REGRESSION" and loss:
                # No signature of the cell shows the failure; the ledger's verdict decides.
                verdict, accepted, note = random_loss_outcome(loss)
        elif kind == "pass" and result == "failed" and loss:
            verdict, accepted, note = random_loss_outcome(loss)
        elif kind == "flaky" and reason.pass_signature is not None and result in ("succeeded", "retried"):
            verdict, accepted, note = judge_pass(reason, test_evidence, peer_role(direction))
        else:
            verdict, accepted = judge_cell(kind, result)
        if verdict == "STALE" and stale == "warn":
            accepted = True
        if loss:
            loss_report.append((direction, peer, test, result, accepted, loss))
        if not accepted:
            failing += 1
        symbols[(direction, peer, test)] = cell_symbol(verdict, accepted, result, kind)
        rows.append((verdict, direction, peer, test, result, kind, note))
    lanes = {d.split("our-")[0] for d, _ in ran_rows}
    for direction in sorted(exp):
        if direction.split("our-")[0] not in lanes:
            continue  # another lane's expectations; this run did not cover that lane
        for peer, tests in exp[direction].items():
            if (direction, peer) not in ran_rows:
                rows.append(("MISSING", direction, peer, "*", "not run", "", "the peer's run produced no result"))
                failing += 1

    noteworthy = [r for r in rows if r[0] not in ("ok",)]
    unproven = [
        (direction, peer, test, kind, reason.why)
        for direction, peers in sorted(exp.items())
        if direction.split("our-")[0] in lanes
        for peer, tests in sorted(peers.items())
        for test in sorted(tests)
        for kind, reason in [expectation(exp, direction, peer, test)]
        if kind in ("known-failure", "flaky") and reason.signature is None
    ]
    print(f"## {'❌' if failing else '✅'} QUIC interop gate — {'%d failing' % failing if failing else 'all cells as expected'}")
    print()
    print(f"{len(cells)} cells; {failing} failing the gate; stale expectations {'fail' if stale == 'fail' else 'warn'}; "
          f"{len(unproven)} unproven expectations (any failure accepted).")
    print()
    if symbols:
        print("### Matrix")
        print()
        print_matrix(symbols)
        print("✅ passed · ❌ fails the gate · ⏭️ peer does not support it · ⚠️ accepted, not a plain pass (known failure, flaky, fingerprinted, retried)")
        print()
    if noteworthy:
        print("| Verdict | Direction | Peer | Test | Result | Expected | Note |")
        print("| --- | --- | --- | --- | --- | --- | --- |")
        for r in noteworthy:
            note = r[6].replace("|", "\\|")
            print(f"| {r[0]} | {r[1]} | {r[2]} | {r[3]} | {r[4]} | {r[5]} | {note} |")
        print()

    if loss_report:
        print(f"### Random-loss failures: what the packet ledger shows ({len(loss_report)})")
        print()
        print("Every attempt that failed under a scenario that drops or corrupts datagrams at random, judged from the "
              "simulator's captures and our qlog (quic-interop-verdict.py). OurFault and Unexplained block; "
              "ExplainedByLoss and PeerFault do not.")
        print()
        for direction, peer, test, result, accepted, attempts in loss_report:
            outcome = "retried and passed" if result == "retried" else "failed"
            print(f"- **{direction} / {peer} / {test}** ({outcome}; {'accepted' if accepted else 'BLOCKS'})")
            for label, verdicts in attempts:
                for v in verdicts:
                    print(f"  - {label}: {describe_verdict(v)}")
        print()

    if unproven:
        print(f"### Unproven expectations ({len(unproven)}): each needs a signature")
        print()
        print("| Direction | Peer | Test | Expected | Why |")
        print("| --- | --- | --- | --- | --- |")
        for direction, peer, test, kind, why in unproven:
            print(f"| {direction} | {peer} | {test} | {kind} | {why.replace('|', chr(92) + '|')} |")
        print()

    if record:
        out = {}
        for (direction, peer, test), (result, _) in sorted(cells.items()):
            kind = expectation(exp, direction, peer, test)[0]
            raw = exp.get(direction, {}).get(peer, {}).get(test)
            previous = next(iter(raw.values())) if isinstance(raw, dict) else ""
            out.setdefault(direction, {}).setdefault(peer, {})[test] = recorded(result, kind, previous)
        with open(record, "w") as f:
            json.dump(out, f, indent=2, sort_keys=True)
            f.write("\n")
        print(f"Recorded today's results as expectations in {record}.")
        return 0
    return 1 if failing else 0


def merge_runner_json(parts):
    """One runner JSON from the shards' (each holds one client and one server): their tests and results together."""
    merged = json.loads(json.dumps(parts[0]))
    for part in parts[1:]:
        merged["tests"] = {**merged.get("tests", {}), **part.get("tests", {})}
        for group in ("results", "measurements"):
            theirs = (part.get(group) or [[]])[0] or []
            if not merged.get(group):
                merged[group] = [[]]
            merged[group][0] = list(merged[group][0] or []) + list(theirs)
        merged["start_time"] = min(merged.get("start_time", part.get("start_time", 0)), part.get("start_time", 0))
        merged["end_time"] = max(merged.get("end_time", 0), part.get("end_time", 0))
    return merged


def merge_evidence(parts):
    """One evidence file from the shards': the tests of each, which no two share."""
    merged = json.loads(json.dumps(parts[0]))
    for part in parts[1:]:
        if (part["direction"], part["peer"]) != (merged["direction"], merged["peer"]):
            raise ValueError(f"evidence of {part['direction']} {part['peer']} among that of {merged['direction']} {merged['peer']}")
        both = sorted(set(merged["tests"]) & set(part["tests"]))
        if both:
            raise ValueError(f"{merged['direction']} {merged['peer']}: tests {both} ran in two shards")
        merged["tests"].update(part["tests"])
    return merged


def cmd_merge(args):
    try:
        return merge_shards(args)
    except ValueError as e:
        print(f"::error title=interop shards::{e}")
        return 1


def merge_shards(args):
    """Puts every shard's files into one directory: a file only one shard wrote is copied, the runner JSONs (.json, .retry,
    .repeat-N) and the evidence of a cell are merged, the reasons are joined, and a log two shards wrote is kept once per
    shard. A cell's tests may run in one shard only, which is also what makes the merged cell what an unsharded job writes."""
    out, shards = args[0], args[1:]
    os.makedirs(out, exist_ok=True)
    by_name = {}
    for shard in shards:
        for name in sorted(os.listdir(shard)):
            if os.path.isfile(os.path.join(shard, name)):
                by_name.setdefault(name, []).append(os.path.join(shard, name))
    for name, paths in sorted(by_name.items()):
        target = os.path.join(out, name)
        if len(paths) == 1:
            shutil.copyfile(paths[0], target)
        elif name.endswith(".evidence.json"):
            with open(target, "w") as f:
                json.dump(merge_evidence([json.load(open(p)) for p in paths]), f)
        elif name.endswith(".reasons.txt"):
            with open(target, "w") as f:
                for p in paths:
                    f.write(open(p).read())
        elif name.endswith(".json") or name.endswith(".retry") or ".repeat-" in name:
            with open(target, "w") as f:
                json.dump(merge_runner_json([json.load(open(p)) for p in paths]), f)
        elif name.endswith(".summary"):
            texts = [open(p).read() for p in paths]
            with open(target, "w") as f:
                f.write(next((t for t in texts if t.strip()), ""))
        else:  # runner logs, crash and wedge reports: each shard's own, never one over another
            stem, dot, ext = name.partition(".")
            for i, p in enumerate(paths, 1):
                shutil.copyfile(p, os.path.join(out, f"{stem}.shard-{i}{dot}{ext}"))
    return 0


def main(argv):
    if len(argv) < 2 or argv[1] not in ("retry", "ran", "judge", "merge"):
        print(__doc__, file=sys.stderr)
        return 2
    return {"retry": cmd_retry, "ran": cmd_ran, "judge": cmd_judge, "merge": cmd_merge}[argv[1]](argv[2:])


if __name__ == "__main__":
    sys.exit(main(sys.argv))

#!/usr/bin/env python3
"""Writes the tape's wrappers for QuicheApi, so that a member added to the interface cannot be left off the tape.

    python3 scripts/gen-quic-tape.py            # rewrites the three generated files under quic-quiche/src/coreTest
    python3 scripts/gen-quic-tape.py --check    # fails if they are not what the interface says

The generated files are test sources: TapeOps (the op numbers, names and argument layout the text dump reads), RecordingQuicheApi
(records each call on a Tape, then calls the api it wraps) and PlayingQuicheApi (answers each call from a tape). What a call
wrote into the core's memory, and what the core drew and gave quiche, is the table below: it is the one hand-kept piece.
"""
import re
import sys
import pathlib

ROOT = pathlib.Path(__file__).resolve().parent.parent
API = ROOT / "quic-quiche/src/quicheMain/kotlin/com/ditchoom/quic/quiche/QuicheApi.kt"
OUT = ROOT / "quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/tape/generated"

# ---- what each call leaves in the core's memory (OUT) and what the core drew and gave quiche (DRAW) ---------------------------------
# (kind, parameter holding the address, length expression, byte limit or None, extra condition or None)
# `r` is the call's answer; parameters are named as in the interface.
HEAD = "DATAGRAM_HEAD_BYTES"
RECV_BYTES = "(if (r is StreamRecvResult.Data) r.bytesRead else 0)"
RECV_STEP_BYTES = "r.fold({ it }, { it }, { 0 }, { 0 }, { 0 }, { 0 })"
PRE = {
    "configSetApplicationProtos": [("HEAD", "protosAddr", "protosLen", 32)],
    "connect": [("DRAW", "scidAddr", "scidLen", None)],
    "accept": [("DRAW", "scidAddr", "scidLen", None)],
    "connNewScid": [("DRAW", "scidAddr", "scidLen", None), ("DRAW", "resetTokenAddr", "16", None)],
    "connNewScidOnPath": [("DRAW", "scidAddr", "scidLen", None), ("DRAW", "resetTokenAddr", "16", None)],
    "configSetStatelessResetToken": [("DRAW", "tokenAddr", "16", None)],
    "configSetTicketKey": [("DRAW", "keyAddr", "keyLen", None)],
    "connSendNewToken": [("DRAW", "buf", "bufLen", 512)],
    "retry": [("DRAW", "newScidAddr", "newScidLen", None), ("DRAW", "tokenAddr", "tokenLen", 512)],
    "connRecv": [("HEAD", "buf", "bufLen", HEAD)],
    "connClose": [("HEAD", "reasonAddr", "reasonLen", 512)],
}
FROM_ANSWER = "(if (r > 0) minOf(r, bufLen) else 0)"
POST = {
    "connSend": [("OUT", "buf", "(if (r > 0) r else 0)", HEAD, None)],
    "connSendFrom": [("OUT", "buf", "(if (r > 0) r else 0)", HEAD, None)],
    "connStreamRecv": [("OUT", "buf", RECV_BYTES, None, None)],
    "connStreamRecvStep": [("OUT", "buf", RECV_STEP_BYTES, None, None)],
    "connDgramRecv": [("OUT", "buf", RECV_BYTES, None, None)],
    "connDgramRecvStep": [("OUT", "buf", RECV_STEP_BYTES, None, None)],
    "connSession": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connTakeNewToken": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connPeerCert": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connPeerCertChainAt": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connPeerRefusal": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connApplicationProto": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connTraceId": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connSourceId": [("OUT", "buf", FROM_ANSWER, None, None)],
    "connPeerClose": [
        (
            "OUT",
            "reasonOut",
            "(when (r) { is QuichePeerClose.Transport -> minOf(r.reasonLength, reasonCapacity); is QuichePeerClose.Application -> minOf(r.reasonLength, reasonCapacity); else -> 0 })",
            None,
            None,
        )
    ],
    "connNewScid": [("OUT", "seqOut", "8", None, "r >= 0")],
    "connMigrateSource": [("OUT", "seqOut", "8", None, "r >= 0")],
    "connPaths": [("OUT", "out", "(minOf(r, maxPaths) * PATH_ROW_BYTES)", None, None)],
    "connDrainRetiredScids": [("OUT", "out", "(if (r > 0) r * RETIRED_SCID_SLOT_BYTES else 0)", None, None)],
    "connReadSourceIds": [("OUT", "out", "(if (r > 0) r * RETIRED_SCID_SLOT_BYTES else 0)", None, None)],
    "negotiateVersion": [("OUT", "outAddr", "(if (r > 0) r else 0)", None, None)],
    "retry": [("OUT", "outAddr", "(if (r > 0) r else 0)", None, None)],
    "refuse": [("OUT", "outAddr", "(if (r > 0) r else 0)", None, None)],
    "headerInfo": [
        ("OUT", "versionOut", "4", None, "r >= 0"),
        ("OUT", "typeOut", "1", None, "r >= 0"),
        ("OUT", "scidLenOut", "8", None, "r >= 0"),
        ("OUT", "dcidLenOut", "8", None, "r >= 0"),
        ("OUT", "tokenLenOut", "8", None, "r >= 0"),
        ("OUTLEN64", "scidOut", "scidLenOut", 255, "r >= 0"),
        ("OUTLEN64", "dcidOut", "dcidLenOut", 255, "r >= 0"),
        ("OUTLEN64", "tokenOut", "tokenLenOut", 1024, "r >= 0"),
    ],
    "connPathEventNext": [
        ("OUT", "localLenOut", "4", None, "r != null"),
        ("OUT", "peerLenOut", "4", None, "r != null"),
        ("OUTLEN32", "localOut", "localLenOut", 128, "r != null"),
        ("OUTLEN32", "peerOut", "peerLenOut", 128, "r != null"),
    ],
}
# A member whose answer is padded with zeros up to the number the answer says (a datagram is kept by its head only).
PAD = {"connSend": ("buf", "(if (r > 0) r else 0)"), "connSendFrom": ("buf", "(if (r > 0) r else 0)")}

# ---- types --------------------------------------------------------------------------------------------------------------------
def slots(name, typ):
    """(slot names, Kotlin Long expressions) of one parameter."""
    e = {
        "Long": [name],
        "Int": [f"{name}.toLong()"],
        "Boolean": [f"if ({name}) 1L else 0L"],
        "QuicheConn": [f"{name}.handle"],
        "QuicheConfig": [f"{name}.handle"],
        "QuicheSendInfo": [f"{name}.handle"],
        "QuicheRecvInfo": [f"{name}.handle"],
        "QuicheStreamIter": [f"{name}.handle"],
        "QuicStreamId": [f"{name}.id"],
        "MultipathId": [f"{name}.value.toLong()"],
        "CarryOrder": [f"{name}.raw"],
        "PathWish": [f"{name}.ordinal.toLong()"],
        "String": [f"{name}.length.toLong()"],
    }
    if typ in e:
        return [name], e[typ]
    if typ == "QuicError":
        return [name + ".app", name + ".code"], [f"if ({name} is QuicError.ApplicationError) 1L else 0L", f"{name}.code"]
    if typ == "PtoCeiling":
        return [name + ".first", name + ".growth", name + ".max"], [
            f"ptoCeilingFirstNanos({name})",
            f"ptoCeilingGrowth({name}).toLong()",
            f"ptoCeilingMaxNanos({name})",
        ]
    raise SystemExit(f"unknown parameter type {typ} for {name}")


def compared(name, typ):
    """Whether a replay compares this parameter with the tape's: addresses and paths differ from run to run."""
    if typ == "String":
        return False
    return not (
        name == "addr"
        or name.endswith("Addr")
        or name.endswith("Out")
        or name in ("buf", "out")
        or name.startswith("seqOut")
    )


# answer type -> (Tape.answer is overloaded on the type, the Cursor reader)
READERS = {
    "Int": "int()",
    "Long": "long()",
    "Boolean": "bool()",
    "QuicheConfig": "config()",
    "QuicheConn": "conn()",
    "QuicheRecvInfo": "recvInfo()",
    "QuicheSendInfo": "sendInfo()",
    "QuicheStreamIter": "streamIter()",
    "QuicheAccept": "accept()",
    "StreamRecvResult": "streamRecvResult()",
    "StreamSendResult": "streamSendResult()",
    "StreamRecvStep": "streamRecvStep()",
    "StreamSendStep": "streamSendStep()",
    "NextStream": "nextStream()",
    "QuicStreamId?": "streamIdOrNull()",
    "Duration?": "durationOrNull()",
    "OwnIdFacts": "ownIdFacts()",
    "PathIdLimit": "pathIdLimit()",
    "PathOpening": "pathOpening()",
    "QuicheNumber": "quicheNumber()",
    "QuichePathEventType?": "pathEventOrNull()",
    "QuicError?": "errorOrNull()",
    "QuichePeerClose": "peerClose()",
    "ProbeOutcome": "probe()",
    "MigrateOutcome": "migrate()",
    "QuicConnStats?": "connStatsOrNull()",
    "QuicPathStats?": "pathStatsOrNull()",
    "PeerTransportParams": "peerParams()",
}


def parse():
    lines = API.read_text().split("\n")
    start = next(i for i, l in enumerate(lines) if l.startswith("internal interface QuicheApi"))
    end = next(i for i in range(start + 1, len(lines)) if lines[i] == "}")
    body = "\n".join(lines[start + 1 : end])
    body = re.sub(r"/\*.*?\*/", "", body, flags=re.S)
    body = re.sub(r"//[^\n]*", "", body)
    funs = []
    for m in re.finditer(r"\n    fun (\w+)\((.*?)\)(?:\s*:\s*([\w<>?.]+))?(?=\s*[={\n])", body, flags=re.S):
        name, params, ret = m.groups()
        ps = []
        for p in re.split(r",\s*(?=\w+\s*:)", params.strip().rstrip(",")):
            p = p.strip()
            if p:
                n, t = p.split(":", 1)
                ps.append((n.strip(), t.strip()))
        funs.append((name, ps, ret or "Unit"))
    return funs


HEADER = "// Generated by scripts/gen-quic-tape.py from QuicheApi.kt: do not edit. `python3 scripts/gen-quic-tape.py --check` fails when it is stale.\n"


def gen_ops(funs):
    o = [HEADER, "package com.ditchoom.quic.quiche.tape\n\n", "/** The number of each QuicheApi member on a tape; the io's and the clock's follow [IO_BASE]. */\n", "internal object TapeOp {\n"]
    for i, (name, ps, ret) in enumerate(funs):
        o.append(f"    const val {name} = {i}\n")
    o.append(f"    const val COUNT = {len(funs)}\n")
    o.append("\n    val NAMES: Array<String> =\n        arrayOf(\n")
    for name, _, _ in funs:
        o.append(f'            "{name}",\n')
    o.append("        )\n\n    /** Each member's argument slots, as `name:compared` (compared 1, 0 for an address), comma separated. */\n    val SLOTS: Array<String> =\n        arrayOf(\n")
    for name, ps, _ in funs:
        s = []
        for pn, pt in ps:
            names, _ = slots(pn, pt)
            c = "1" if compared(pn, pt) else "0"
            s += [f"{n}:{c}" for n in names]
        o.append(f'            "{",".join(s)}",\n')
    o.append("        )\n\n    /** Each member's answer type. */\n    val ANSWERS: Array<String> =\n        arrayOf(\n")
    for _, _, ret in funs:
        o.append(f'            "{ret}",\n')
    o.append("        )\n}\n")
    return "".join(o)


def seg_calls(spec, indent, phase):
    out = []
    for kind, param, length, limit, cond in spec:
        yield (kind, param, length, limit, cond)


def gen_recording(funs):
    o = [
        HEADER,
        "package com.ditchoom.quic.quiche.tape\n\n",
        "import com.ditchoom.quic.QuicError\nimport com.ditchoom.quic.QuicStreamId\nimport com.ditchoom.quic.quiche.*\nimport kotlin.time.Duration\n\n",
        "/** A [QuicheApi] that tells [tape] each call and its answer, then forwards it to [inner]. */\n",
        "internal class RecordingQuicheApi(\n    private val inner: QuicheApi,\n    val tape: Tape = Tape(),\n) : QuicheApi {\n",
        "    init {\n        // The clock pin is bound to the backend object: this wrapper pins the same clock.\n        (QuicheClockPins.of(inner) as? PinLookup.Bound)?.let { QuicheClockPins.bind(this, it.pin) }\n    }\n\n",
    ]
    for i, (name, ps, ret) in enumerate(funs):
        sig = ", ".join(f"{n}: {t}" for n, t in ps)
        o.append(f"    override fun {name}({sig}): {ret} {{\n")
        o.append(f"        tape.open(TapeOp.{name})\n")
        for pn, pt in ps:
            for e in slots(pn, pt)[1]:
                o.append(f"        tape.arg({e})\n")
        for kind, param, length, limit in PRE.get(name, []):
            pi = [n for n, _ in ps].index(param)
            lim = f", limit = {limit}" if limit else ""
            o.append(f"        tape.segment(SegmentKind.{kind}, {pi}, {param}, {length}{lim})\n")
        args = ", ".join(n for n, _ in ps)
        if ret == "Unit":
            o.append("        var threw = true\n        try {\n")
            o.append(f"            inner.{name}({args})\n")
            posts = POST.get(name, [])
            o.append("            threw = false\n        } finally {\n            tape.close(threw)\n        }\n    }\n\n")
            continue
        o.append("        var threw = true\n        try {\n")
        o.append(f"            val r = inner.{name}({args})\n")
        for kind, param, length, limit, cond in POST.get(name, []):
            pi = [n for n, _ in ps].index(param)
            lim = f", limit = {limit}" if limit else ""
            pre = f"if ({cond}) " if cond else ""
            if kind == "OUT":
                o.append(f"            {pre}tape.segment(SegmentKind.OUT, {pi}, {param}, {length}{lim})\n")
            elif kind == "OUTLEN64":
                o.append(f"            {pre}tape.segmentOfLength(SegmentKind.OUT, {pi}, {param}, {length}, {limit})\n")
            elif kind == "OUTLEN32":
                o.append(f"            {pre}tape.segmentOfInt(SegmentKind.OUT, {pi}, {param}, {length}, {limit})\n")
        o.append("            tape.answer(r)\n            threw = false\n            return r\n        } finally {\n            tape.close(threw)\n        }\n    }\n\n")
    o.append("}\n")
    return "".join(o)


def gen_playing(funs):
    o = [
        HEADER,
        "package com.ditchoom.quic.quiche.tape\n\n",
        "import com.ditchoom.quic.QuicError\nimport com.ditchoom.quic.QuicStreamId\nimport com.ditchoom.quic.quiche.*\nimport kotlin.time.Duration\n\n",
        "/** A [QuicheApi] that answers each call from the tape [player] holds, and writes what quiche wrote into the core's memory. */\n",
        "internal class PlayingQuicheApi(\n    private val player: TapePlayer,\n) : QuicheApi {\n",
    ]
    for name, ps, ret in funs:
        sig = ", ".join(f"{n}: {t}" for n, t in ps)
        o.append(f"    override fun {name}({sig}): {ret} {{\n")
        o.append(f"        val call = player.next(TapeOp.{name})\n")
        for pn, pt in ps:
            for e in slots(pn, pt)[1]:
                o.append(f"        call.arg({e})\n")
        for kind, param, length, limit in PRE.get(name, []):
            pi = [n for n, _ in ps].index(param)
            lim = f", limit = {limit}" if limit else ""
            o.append(f"        call.segment(SegmentKind.{kind}, {pi}, {param}, {length}{lim})\n")
        if ret != "Unit":
            if ret not in READERS:
                raise SystemExit(f"no reader for {ret}")
            o.append(f"        val r = call.answers.{READERS[ret]}\n")
        addrs = ", ".join(f"{n}" if t == "Long" else "0L" for n, t in ps)
        pad = PAD.get(name)
        padArg = ""
        if pad:
            padArg = f", {[n for n, _ in ps].index(pad[0])}, {pad[1]}"
        if name in POST:
            o.append(f"        call.out(longArrayOf({addrs}){padArg})\n")
        o.append("        call.done()\n")
        if ret != "Unit":
            o.append("        return r\n")
        o.append("    }\n\n")
    o.append("}\n")
    return "".join(o)


def gen_overlap(funs):
    o = [
        HEADER,
        "package com.ditchoom.quic.quiche.tape\n\n",
        "import com.ditchoom.quic.QuicError\nimport com.ditchoom.quic.QuicStreamId\nimport com.ditchoom.quic.quiche.*\nimport kotlin.time.Duration\n\n",
        "/** A [QuicheApi] that asks [guard] about the connection (or config) each call is on, so that a second thread inside the same one is named. */\n",
        "internal class OverlapCheckQuicheApi(\n    private val inner: QuicheApi,\n    private val guard: OverlapGuard,\n) : QuicheApi {\n",
        "    init {\n        (QuicheClockPins.of(inner) as? PinLookup.Bound)?.let { QuicheClockPins.bind(this, it.pin) }\n    }\n\n",
    ]
    for name, ps, ret in funs:
        sig = ", ".join(f"{n}: {t}" for n, t in ps)
        args = ", ".join(n for n, _ in ps)
        key = next((f"{n}.handle" for n, t in ps if t in ("QuicheConn", "QuicheConfig")), None)
        o.append(f"    override fun {name}({sig}): {ret} {{\n")
        if key is None:
            o.append(f"        return inner.{name}({args})\n    }}\n\n" if ret != "Unit" else f"        inner.{name}({args})\n    }}\n\n")
            continue
        o.append(f"        val key = {key}\n        val owned = guard.enter(key, \"{name}\")\n        try {{\n")
        o.append(f"            return inner.{name}({args})\n" if ret != "Unit" else f"            inner.{name}({args})\n")
        o.append("        } finally {\n            guard.leave(key, owned)\n        }\n    }\n\n")
    o.append("}\n")
    return "".join(o)


def main():
    funs = parse()
    files = {
        "TapeOps.generated.kt": gen_ops(funs),
        "RecordingQuicheApi.generated.kt": gen_recording(funs),
        "PlayingQuicheApi.generated.kt": gen_playing(funs),
        "OverlapCheckQuicheApi.generated.kt": gen_overlap(funs),
    }
    stale = False
    for name, text in files.items():
        path = OUT / name
        if "--check" in sys.argv:
            if not path.exists() or path.read_text() != text:
                print(f"stale: {path}")
                stale = True
        else:
            path.write_text(text)
    if "--check" in sys.argv:
        sys.exit(1 if stale else 0)
    print(f"{len(funs)} members")


main()

package com.ditchoom.websocket.conformance

import com.ditchoom.websocket.conformance.Ev.Msg
import com.ditchoom.websocket.conformance.Ev.Pong

/*
 * Autobahn|Testsuite sections 1-7 and 10 (the cases a fuzzingserver runs against a client), one row per case.
 *
 * Each row is a transcription of the case class in autobahntestsuite 0.8.2 (`case/caseN_*.py`): the frames its `onOpen`
 * sends, the `expected[...]` events and the `expectedClose` it checks. The ids, the payload bytes and the expectations
 * are the testsuite's own; nothing is read from a case description. Sections 6.5-6.23 are the testsuite's UTF-8
 * sequence table (`case6_x_x.py`), ported group by group.
 */

private val hw = "Hello, world!".bytes()

private fun String.bytes() = Bytes(encodeToByteArray())

private fun fill(
    b: Int,
    n: Int,
) = Bytes(ByteArray(n) { b.toByte() })

/** Bytes from a mix of ASCII text, byte values and [Bytes]: how the testsuite writes its Python 2 literals. */
private fun cat(vararg parts: Any): Bytes {
    val out = ArrayList<Byte>()
    for (p in parts) {
        when (p) {
            is String -> p.encodeToByteArray().forEach { out += it }
            is Int -> out += p.toByte()
            is Bytes -> p.b.forEach { out += it }
            else -> throw IllegalArgumentException("$p")
        }
    }
    return Bytes(out.toByteArray())
}

/** A close frame's payload: the code, then the reason. */
private fun closeBody(
    code: Int,
    reason: Bytes = Bytes.None,
) = cat(code shr 8 and 0xFF, code and 0xFF, reason)

private val none = Bytes.None
private val vss = cat(0xCE, 0xBA, 0xE1, 0xBD, 0xB9, 0xCF, 0x83, 0xCE, 0xBC, 0xCE, 0xB5)

private class Script {
    val steps = ArrayList<Step>()

    fun frame(
        opcode: Int,
        payload: Bytes = none,
        fin: Boolean = true,
        rsv: Int = 0,
        chop: Int? = null,
    ) {
        steps += Step.Frame(opcode, payload, fin, rsv, chop)
    }

    /** `sendClose` / `sendCloseFrame`: a close frame the fuzzingserver's own state machine knows it sent. */
    fun close(payload: Bytes = none) {
        steps += Step.Frame(8, payload, closing = true)
    }

    fun pause(tag: String? = null) {
        steps += Step.Pause(tag)
    }

    fun raw(bytes: Bytes) {
        steps += Step.Raw(bytes)
    }

    /** `sendMessage`: one frame, or frames of [fragment] bytes. */
    fun message(
        payload: Bytes,
        binary: Boolean = false,
        fragment: Int? = null,
    ) {
        val opcode = if (binary) 2 else 1
        if (fragment == null || payload.size <= fragment) {
            frame(opcode, payload)
            return
        }
        var i = 0
        while (i < payload.size) {
            val j = minOf(i + fragment, payload.size)
            frame(if (i == 0) opcode else 0, Bytes(payload.b.copyOfRange(i, j)), fin = j == payload.size)
            i = j
        }
    }
}

/** The client echoes everything and the handshake ends cleanly, closed first by the fuzzingserver. */
private fun echoes(vararg events: Ev) = Expect(events.toList(), emptyList(), CloseExpect.Required(true, listOf(1000), true))

/** The client fails the connection with [code]; [events] are what it echoed before it noticed. */
private fun fails(
    code: Int,
    vararg events: Ev,
    nonStrict: List<List<Ev>> = emptyList(),
    failFast: Boolean = false,
) = Expect(events.toList(), nonStrict, CloseExpect.Required(false, listOf(code), false, failFast))

private fun MutableList<AutobahnRow>.case(
    id: String,
    what: String,
    expect: Expect,
    tail: Tail = Tail.Drop,
    autoClose: Boolean = true,
    script: Script.() -> Unit,
) {
    add(AutobahnRow(AutobahnId.of(id), what, Script().apply(script).steps, tail, autoClose, expect))
}

internal val autobahnRows: List<AutobahnRow> =
    buildList {
        framing()
        pingPong()
        reservedBits()
        opcodes()
        fragmentation()
        utf8()
        closeHandling()
        misc()
    }.sortedBy { it.id }

// ── 1 Framing ───────────────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.framing() {
    val sizes = listOf(0, 125, 126, 127, 128, 65535, 65536, 65536)
    sizes.forEachIndexed { i, n ->
        val chop = if (i == 7) 997 else null
        case("1.1.${i + 1}", "Send text message with payload of length $n.", echoes(Msg(false, fill('*'.code, n)))) {
            frame(1, fill('*'.code, n), chop = chop)
        }
        case("1.2.${i + 1}", "Send binary message with payload of length $n.", echoes(Msg(true, fill(0xFE, n)))) {
            frame(2, fill(0xFE, n), chop = chop)
        }
    }
}

// ── 2 Pings and pongs ───────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.pingPong() {
    val bin = cat(0x00, 0xFF, 0xFE, 0xFD, 0xFC, 0xFB, 0x00, 0xFF)
    case("2.1", "Send ping with empty payload.", echoes(Pong(none)), Tail.CloseAfter) { frame(9) }
    case("2.2", "Send ping with small text payload.", echoes(Pong(hw)), Tail.CloseAfter) { frame(9, hw) }
    case("2.3", "Send ping with small binary (non UTF-8) payload.", echoes(Pong(bin)), Tail.CloseAfter) { frame(9, bin) }
    case("2.4", "Send ping with binary payload of 125 octets.", echoes(Pong(fill(0xFE, 125))), Tail.CloseAfter) {
        frame(9, fill(0xFE, 125))
    }
    case("2.5", "Send ping with binary payload of 126 octets.", fails(1002)) { frame(9, fill(0xFE, 126)) }
    case("2.6", "Send ping with binary payload of 125 octets, in octet-wise chops.", echoes(Pong(fill(0xFE, 125))), Tail.CloseAfter) {
        frame(9, fill(0xFE, 125), chop = 1)
    }
    case("2.7", "Send unsolicited pong with empty payload.", echoes(), Tail.CloseAfter) {
        frame(10)
        close(closeBody(1000))
    }
    case("2.8", "Send unsolicited pong with payload.", echoes(), Tail.CloseAfter) {
        frame(10, "unsolicited pong payload".bytes())
        close(closeBody(1000))
    }
    case("2.9", "Send unsolicited pong with payload, then a ping.", echoes(Pong("ping payload".bytes())), Tail.CloseAfter) {
        frame(10, "unsolicited pong payload".bytes())
        frame(9, "ping payload".bytes())
    }
    for ((id, chop) in listOf("2.10" to null, "2.11" to 1)) {
        val payloads = (0 until 10).map { "payload-$it".bytes() }
        case(id, "Send 10 pings with payload.", echoes(*payloads.map { Pong(it) }.toTypedArray()), Tail.CloseAfter) {
            for (p in payloads) frame(9, p, chop = chop)
        }
    }
}

// ── 3 Reserved bits ─────────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.reservedBits() {
    val bin = cat(0x00, 0xFF, 0xFE, 0xFD, 0xFC, 0xFB, 0x00, 0xFF)
    case("3.1", "Send small text message with RSV = 1.", fails(1002)) { frame(1, hw, rsv = 1) }
    for ((id, rsv, chop) in listOf(Triple("3.2", 2, null), Triple("3.3", 3, null), Triple("3.4", 4, 1))) {
        case(
            id,
            "Send small text message, then again with RSV = $rsv, then a ping.",
            fails(1002, Msg(false, hw), nonStrict = listOf(emptyList())),
        ) {
            frame(1, hw, chop = chop)
            frame(1, hw, rsv = rsv, chop = chop)
            frame(9, chop = chop)
        }
    }
    case("3.5", "Send small binary message with RSV = 5.", fails(1002)) { frame(2, bin, rsv = 5) }
    case("3.6", "Send small binary message with RSV = 6.", fails(1002)) { frame(2, hw, rsv = 6) }
    case("3.7", "Send close with RSV = 7.", fails(1002)) { frame(8, rsv = 7) }
}

// ── 4 Opcodes ───────────────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.opcodes() {
    val reserved = "reserved opcode payload".bytes()
    case("4.1.1", "Send frame with reserved non-control opcode 3.", fails(1002)) { frame(3) }
    case("4.1.2", "Send frame with reserved non-control opcode 4 and non-empty payload.", fails(1002)) { frame(4, reserved) }
    case("4.2.1", "Send frame with reserved control opcode 11.", fails(1002)) { frame(11) }
    case("4.2.2", "Send frame with reserved control opcode 12 and non-empty payload.", fails(1002)) { frame(12, reserved) }
    // text, a frame with a reserved opcode (with the payload from the testsuite), then a ping; the last two in octet-wise chops for x.5
    for ((id, opcode, payload, chop) in listOf(
        Quad("4.1.3", 5, none, null),
        Quad("4.1.4", 6, hw, null),
        Quad("4.1.5", 7, hw, 1),
        Quad("4.2.3", 13, none, null),
        Quad("4.2.4", 14, hw, null),
        Quad("4.2.5", 15, hw, 1),
    )) {
        case(
            id,
            "Send small text message, then a frame with reserved opcode $opcode, then a ping.",
            fails(1002, Msg(false, hw), nonStrict = listOf(emptyList())),
        ) {
            frame(1, hw, chop = chop)
            frame(opcode, payload, chop = chop)
            frame(9, chop = chop)
        }
    }
}

private data class Quad(
    val id: String,
    val opcode: Int,
    val payload: Bytes,
    val chop: Int?,
)

// ── 5 Fragmentation ─────────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.fragmentation() {
    val f1 = "fragment1".bytes()
    val f2 = "fragment2".bytes()
    val f3 = "fragment3".bytes()
    val f4 = "fragment4".bytes()
    val f5 = "fragment5".bytes()
    val whole = cat(f1, f2)
    val ping = "ping payload".bytes()
    case("5.1", "Send ping fragmented into 2 fragments.", fails(1002)) {
        frame(9, f1, fin = false)
        frame(0, f2)
    }
    case("5.2", "Send pong fragmented into 2 fragments.", fails(1002)) {
        frame(10, f1, fin = false)
        frame(0, f2)
    }
    for ((id, chop) in listOf("5.3" to null, "5.4" to null, "5.5" to 1)) {
        case(id, "Send text message fragmented into 2 fragments.", echoes(Msg(false, whole)), Tail.CloseAfter) {
            frame(1, f1, fin = false, chop = chop)
            frame(0, f2, chop = chop)
        }
    }
    for ((id, chop) in listOf("5.6" to null, "5.7" to null, "5.8" to 1)) {
        case(
            id,
            "Send text message fragmented into 2 fragments, one ping in between.",
            echoes(Pong(ping), Msg(false, whole)),
            Tail.CloseAfter,
        ) {
            frame(1, f1, fin = false, chop = chop)
            frame(9, ping, chop = chop)
            frame(0, f2, chop = chop)
        }
    }
    val nothing = "non-continuation payload".bytes()
    val hello = "Hello, world!".bytes()
    for ((id, fin, chop) in listOf(
        Triple("5.9", true, null),
        Triple("5.10", true, null),
        Triple("5.11", true, 1),
        Triple("5.12", false, null),
        Triple("5.13", false, null),
        Triple("5.14", false, 1),
    )) {
        case(id, "Send unfragmented text message after a continuation frame with nothing to continue.", fails(1002)) {
            frame(0, nothing, fin = fin, chop = chop)
            frame(1, hello, chop = chop)
        }
    }
    case(
        "5.15",
        "Text message in 2 fragments, then a continuation with nothing to continue, then text.",
        fails(1002, Msg(false, whole), nonStrict = listOf(emptyList())),
    ) {
        frame(1, f1, fin = false)
        frame(0, f2)
        frame(0, f3, fin = false)
        frame(1, f4)
    }
    case("5.16", "Repeated 2x: continuation with FIN = false (nothing to continue), then text in 2 fragments.", fails(1002)) {
        repeat(2) {
            frame(0, f1, fin = false)
            frame(1, f2, fin = false)
            frame(0, f3)
        }
    }
    case("5.17", "Repeated 2x: continuation with FIN = true (nothing to continue), then text in 2 fragments.", fails(1002)) {
        repeat(2) {
            frame(0, f1)
            frame(1, f2, fin = false)
            frame(0, f3)
        }
    }
    case("5.18", "Send text message in 2 fragments, both with opcode text.", fails(1002)) {
        frame(1, f1, fin = false)
        frame(1, f2)
    }
    val pings = listOf("pongme 1!".bytes(), "pongme 2!".bytes())
    for (id in listOf("5.19", "5.20")) {
        case(
            id,
            "A fragmented text message with pings in between, a pause in the middle.",
            echoes(Pong(pings[0]), Pong(pings[1]), Msg(false, cat(f1, f2, f3, f4, f5))),
            Tail.CloseAfter,
        ) {
            frame(1, f1, fin = false)
            frame(0, f2, fin = false)
            frame(9, pings[0])
            pause()
            frame(0, f3, fin = false)
            frame(0, f4, fin = false)
            frame(9, pings[1])
            frame(0, f5)
        }
    }
}

// ── 6 UTF-8 handling ────────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.utf8() {
    val invalid1007 = { fails(1007, failFast = true) }
    case("6.1.1", "Send a text message with payload of length 0.", echoes(Msg(false, none)), Tail.CloseAfter) { frame(1) }
    case("6.1.2", "Send a fragmented text message with three empty fragments.", echoes(Msg(false, none)), Tail.CloseAfter) {
        frame(1, fin = false)
        frame(0, fin = false)
        frame(0)
    }
    val middle = "middle frame payload".bytes()
    case("6.1.3", "Send a fragmented text message with an empty first and last fragment.", echoes(Msg(false, middle)), Tail.CloseAfter) {
        frame(1, fin = false)
        frame(0, middle, fin = false)
        frame(0)
    }
    val valid = "Hello-µ@ßöäüàá-UTF-8!!".bytes()
    case("6.2.1", "Send a valid UTF-8 text message in one fragment.", echoes(Msg(false, valid)), Tail.CloseAfter) { message(valid) }
    val p1 = "Hello-µ@ßöä".bytes()
    val p2 = "üàá-UTF-8!!".bytes()
    case(
        "6.2.2",
        "Send a valid UTF-8 text message in two fragments (fragmented on code point).",
        echoes(Msg(false, cat(p1, p2))),
        Tail.CloseAfter,
    ) {
        frame(1, p1, fin = false)
        frame(0, p2)
    }
    case(
        "6.2.3",
        "Send a valid UTF-8 text message in fragments of 1 octet (fragmented on code point).",
        echoes(Msg(false, valid)),
        Tail.CloseAfter,
    ) {
        message(valid, fragment = 1)
    }
    case(
        "6.2.4",
        "Send a valid UTF-8 text message in fragments of 1 octet, frames ending inside code points.",
        echoes(Msg(false, vss)),
        Tail.CloseAfter,
    ) {
        message(vss, fragment = 1)
    }
    val bad1 = vss
    val bad2 = cat(0xED, 0xA0, 0x80)
    val bad3 = cat(0x65, 0x64, 0x69, 0x74, 0x65, 0x64)
    case("6.3.1", "Send invalid UTF-8 text message unfragmented.", invalid1007()) { message(cat(bad1, bad2, bad3)) }
    case(
        "6.3.2",
        "Send invalid UTF-8 text message in fragments of 1 octet.",
        invalid1007(),
    ) { message(cat(bad1, bad2, bad3), fragment = 1) }

    // 6.4.x: fail fast. The invalid byte is the 13th (0x90 of f4 90 80 80); the client must have closed before the
    // second wait is over (strict), or at least before the end (non-strict).
    val q1 = vss
    val q2 = cat(0xF4, 0x90, 0x80, 0x80)
    val q3 = cat(0x65, 0x64, 0x69, 0x74, 0x65, 0x64)
    val all = cat(q1, q2, q3)
    val failFast =
        Expect(
            listOf(Ev.Timeout("A")),
            listOf(listOf(Ev.Timeout("A"), Ev.Timeout("B"))),
            CloseExpect.Required(false, listOf(1007), false, failFast = true),
        )

    fun part(
        from: Int,
        to: Int,
    ) = Bytes(all.b.copyOfRange(from, to))
    case("6.4.1", "Send invalid UTF-8 text message in 3 fragments (valid, invalid, valid), waiting between them.", failFast) {
        frame(1, q1, fin = false)
        pause("A")
        frame(0, q2, fin = false)
        pause("B")
        frame(0, q3)
    }
    case("6.4.2", "Same as 6.4.1 with the invalid octet alone in the second fragment.", failFast) {
        frame(1, part(0, 12), fin = false)
        pause("A")
        frame(0, part(12, 13), fin = false)
        pause("B")
        frame(0, part(13, all.size))
    }
    // one frame of the whole length, written in three chops (the testsuite's beginMessageFrame / sendMessageFrameData)
    val head = byteArrayOf(0x01, all.size.toByte())
    case("6.4.3", "Same as 6.4.1, in 3 chops of one frame.", failFast) {
        raw(cat(head[0].toInt(), head[1].toInt(), q1))
        pause("A")
        raw(q2)
        pause("B")
        raw(q3)
        frame(0)
    }
    case("6.4.4", "Same as 6.4.2, in 3 chops of one frame.", failFast) {
        raw(cat(head[0].toInt(), head[1].toInt(), part(0, 12)))
        pause("A")
        raw(part(12, 13))
        pause("B")
        raw(part(13, all.size))
        frame(0)
    }
    utf8Sequences()
}

/** `case6_x_x.py`: 6.5 to 6.23, one case per sequence, as one text message; valid ones are echoed, invalid ones fail 1007. */
private fun MutableList<AutobahnRow>.utf8Sequences() {
    var groupNo = 5

    fun group(vararg sequences: Pair<Boolean, Bytes>) {
        sequences.forEachIndexed { j, (valid, payload) ->
            val id = "6.$groupNo.${j + 1}"
            if (valid) {
                case(id, "Send a text message with payload which is valid UTF-8 in one fragment.", echoes(Msg(false, payload)), Tail.Drop) {
                    message(payload)
                }
            } else {
                case(
                    id,
                    "Send a text message with payload which is not valid UTF-8 in one fragment.",
                    fails(1007, failFast = true),
                ) { message(payload) }
            }
        }
        groupNo++
    }

    fun v(vararg p: Any) = true to cat(*p)

    fun x(vararg p: Any) = false to cat(*p)
    // 1 some correct UTF-8 text
    group(
        v("hello", 0x24, "world"),
        v("hello", 0xC2, 0xA2, "world"),
        v("hello", 0xE2, 0x82, 0xAC, "world"),
        v("hello", 0xF0, 0xA4, 0xAD, 0xA2, "world"),
        true to vss,
    )
    // all prefixes of a valid string: valid where the prefix ends on a code point
    val boundaries = setOf(2, 5, 7, 9, 11)
    group(*(1..vss.size).map { (it in boundaries) to Bytes(vss.b.copyOfRange(0, it)) }.toTypedArray())
    // 2.1 first possible sequence of a certain length
    group(v(0x00), v(0xC2, 0x80), v(0xE0, 0xA0, 0x80), v(0xF0, 0x90, 0x80, 0x80))
    group(x(0xF8, 0x88, 0x80, 0x80, 0x80), x(0xFC, 0x84, 0x80, 0x80, 0x80, 0x80))
    // 2.2 last possible sequence of a certain length
    group(v(0x7F), v(0xDF, 0xBF), v(0xEF, 0xBF, 0xBF), v(0xF4, 0x8F, 0xBF, 0xBF))
    group(x(0xF7, 0xBF, 0xBF, 0xBF), x(0xFB, 0xBF, 0xBF, 0xBF, 0xBF), x(0xFD, 0xBF, 0xBF, 0xBF, 0xBF, 0xBF))
    // 2.3 other boundary conditions
    group(v(0xED, 0x9F, 0xBF), v(0xEE, 0x80, 0x80), v(0xEF, 0xBF, 0xBD), v(0xF4, 0x8F, 0xBF, 0xBF), x(0xF4, 0x90, 0x80, 0x80))
    // 3.1 unexpected continuation bytes
    group(
        x(0x80),
        x(0xBF),
        x(0x80, 0xBF),
        x(0x80, 0xBF, 0x80),
        x(0x80, 0xBF, 0x80, 0xBF),
        x(0x80, 0xBF, 0x80, 0xBF, 0x80),
        x(0x80, 0xBF, 0x80, 0xBF, 0x80, 0xBF),
        false to Bytes(ByteArray(0xBF - 0x80) { (0x80 + it).toByte() }),
    )
    // 3.2 lonely start characters: each start byte followed by a space
    val lonely =
        listOf(0xC0 to 0xDF, 0xE0 to 0xEF, 0xF0 to 0xF7, 0xF8 to 0xFB, 0xFC to 0xFD).map { (from, to) ->
            val out = ArrayList<Byte>()
            for (i in from until to) {
                out += i.toByte()
                out += 0x20
            }
            false to Bytes(out.toByteArray())
        }
    group(*lonely.toTypedArray())
    // 3.3 sequences with the last continuation byte missing
    val missing =
        listOf(
            cat(0xC0),
            cat(0xE0, 0x80),
            cat(0xF0, 0x80, 0x80),
            cat(0xF8, 0x80, 0x80, 0x80),
            cat(0xFC, 0x80, 0x80, 0x80, 0x80),
            cat(0xDF),
            cat(0xEF, 0xBF),
            cat(0xF7, 0xBF, 0xBF),
            cat(0xFB, 0xBF, 0xBF, 0xBF),
            cat(0xFD, 0xBF, 0xBF, 0xBF, 0xBF),
        )
    group(*missing.map { false to it }.toTypedArray())
    // 3.4 concatenation of incomplete sequences, 3.5 impossible bytes
    group(false to cat(*missing.toTypedArray()))
    group(x(0xFE), x(0xFF), x(0xFE, 0xFE, 0xFF, 0xFF))
    // 4.1 overlong ASCII, 4.2 maximum overlong, 4.3 overlong NUL
    group(
        x(0xC0, 0xAF),
        x(0xE0, 0x80, 0xAF),
        x(0xF0, 0x80, 0x80, 0xAF),
        x(0xF8, 0x80, 0x80, 0x80, 0xAF),
        x(0xFC, 0x80, 0x80, 0x80, 0x80, 0xAF),
    )
    group(
        x(0xC1, 0xBF),
        x(0xE0, 0x9F, 0xBF),
        x(0xF0, 0x8F, 0xBF, 0xBF),
        x(0xF8, 0x87, 0xBF, 0xBF, 0xBF),
        x(0xFC, 0x83, 0xBF, 0xBF, 0xBF, 0xBF),
    )
    group(
        x(0xC0, 0x80),
        x(0xE0, 0x80, 0x80),
        x(0xF0, 0x80, 0x80, 0x80),
        x(0xF8, 0x80, 0x80, 0x80, 0x80),
        x(0xFC, 0x80, 0x80, 0x80, 0x80, 0x80),
    )
    // 5.1 single UTF-16 surrogates, 5.2 paired
    group(
        x(0xED, 0xA0, 0x80),
        x(0xED, 0xAD, 0xBF),
        x(0xED, 0xAE, 0x80),
        x(0xED, 0xAF, 0xBF),
        x(0xED, 0xB0, 0x80),
        x(0xED, 0xBE, 0x80),
        x(0xED, 0xBF, 0xBF),
    )
    group(
        x(0xED, 0xA0, 0x80, 0xED, 0xB0, 0x80),
        x(0xED, 0xA0, 0x80, 0xED, 0xBF, 0xBF),
        x(0xED, 0xAD, 0xBF, 0xED, 0xB0, 0x80),
        x(0xED, 0xAD, 0xBF, 0xED, 0xBF, 0xBF),
        x(0xED, 0xAE, 0x80, 0xED, 0xB0, 0x80),
        x(0xED, 0xAE, 0x80, 0xED, 0xBF, 0xBF),
        x(0xED, 0xAF, 0xBF, 0xED, 0xB0, 0x80),
        x(0xED, 0xAF, 0xBF, 0xED, 0xBF, 0xBF),
    )
    // 5.3 non-characters (valid UTF-8)
    val nonCharacters = ArrayList<Pair<Boolean, Bytes>>()
    nonCharacters += v(0xEF, 0xBF, 0xBE)
    nonCharacters += v(0xEF, 0xBF, 0xBF)
    for (z1 in listOf(0xF0, 0xF1, 0xF2, 0xF3, 0xF4)) {
        for (z2 in listOf(0x8F, 0x9F, 0xAF, 0xBF)) {
            if (z1 == 0xF4 && z2 != 0x8F) continue
            for (z3 in listOf(0xBE, 0xBF)) {
                if (z1 == 0xF0 && z2 == 0x8F) continue // overlong
                nonCharacters += v(z1, z2, 0xBF, z3)
            }
        }
    }
    group(*nonCharacters.toTypedArray())
    // specials
    group(
        v(0xEF, 0xBF, 0xB9),
        v(0xEF, 0xBF, 0xBA),
        v(0xEF, 0xBF, 0xBB),
        v(0xEF, 0xBF, 0xBC),
        v(0xEF, 0xBF, 0xBD),
        v(0xEF, 0xBF, 0xBE),
        v(0xEF, 0xBF, 0xBF),
    )
}

// ── 7 Close handling ────────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.closeHandling() {
    val hello = "Hello World!".bytes()
    val closedFirst = { codes: List<Int>, clean: Boolean -> Expect(emptyList(), emptyList(), CloseExpect.Required(true, codes, clean)) }
    case("7.1.1", "Send a message followed by a close frame.", echoes(Msg(false, hello))) { frame(1, hello) }
    case("7.1.2", "Send two close frames.", closedFirst(listOf(1000), true), autoClose = false) {
        close(closeBody(1000))
        frame(8)
    }
    case("7.1.3", "Send a ping after a close message.", closedFirst(listOf(1000), true), autoClose = false) {
        close(closeBody(1000))
        frame(9)
    }
    case("7.1.4", "Send a text message after sending a close frame.", closedFirst(listOf(1000), true), autoClose = false) {
        close(closeBody(1000))
        frame(1, hello)
    }
    case("7.1.5", "Send message fragment1 followed by close then fragment.", closedFirst(listOf(1000), true), autoClose = false) {
        frame(1, "fragment1".bytes(), fin = false)
        close(closeBody(1000))
        frame(0, "fragment2".bytes())
    }
    val repeated = "BAsd7&jh23".bytes()
    case(
        "7.1.6",
        "Send 256K message followed by close then a ping.",
        Expect(listOf(Msg(false, hello)), listOf(emptyList()), CloseExpect.Informational),
        autoClose = false,
    ) {
        frame(1, Bytes(ByteArray(256 * 1024) { repeated.b[it % repeated.size] }))
        frame(1, hello)
        close(closeBody(1000))
        frame(9)
    }
    case(
        "7.3.1",
        "Send a close frame with payload length 0 (no close code, no close reason).",
        closedFirst(listOf(1000), true),
        autoClose = false,
    ) {
        close()
    }
    case("7.3.2", "Send a close frame with payload length 1.", closedFirst(listOf(1002), false), autoClose = false) {
        close("a".bytes())
    }
    case(
        "7.3.3",
        "Send a close frame with payload length 2 (regular close with a code).",
        closedFirst(listOf(1000), true),
        autoClose = false,
    ) {
        close(closeBody(1000))
    }
    case("7.3.4", "Send a close frame with close code and close reason.", closedFirst(listOf(1000), true), autoClose = false) {
        close(closeBody(1000, hello))
    }
    case(
        "7.3.5",
        "Send a close frame with close code and close reason of maximum length (123).",
        closedFirst(listOf(1000), true),
        autoClose = false,
    ) {
        close(closeBody(1000, fill('*'.code, 123)))
    }
    case(
        "7.3.6",
        "Send a close frame with close code and a close reason too long (124).",
        closedFirst(listOf(1002), false),
        autoClose = false,
    ) {
        close(closeBody(1000, fill('*'.code, 124)))
    }
    case("7.5.1", "Send a close frame with invalid UTF8 payload.", closedFirst(listOf(1002, 1007), false), autoClose = false) {
        close(
            closeBody(
                1000,
                cat(0xCE, 0xBA, 0xE1, 0xBD, 0xB9, 0xCF, 0x83, 0xCE, 0xBC, 0xCE, 0xB5, 0xED, 0xA0, 0x80, 0x65, 0x64, 0x69, 0x74, 0x65, 0x64),
            ),
        )
    }
    listOf(1000, 1001, 1002, 1003, 1007, 1008, 1009, 1010, 1011, 3000, 3999, 4000, 4999).forEachIndexed { i, code ->
        case("7.7.${i + 1}", "Send close with valid close code $code.", closedFirst(listOf(1000, code), true), autoClose = false) {
            close(closeBody(code))
        }
    }
    listOf(0, 999, 1004, 1005, 1006, 1016, 1100, 2000, 2999).forEachIndexed { i, code ->
        case("7.9.${i + 1}", "Send close with invalid close code $code.", closedFirst(listOf(1002), false), autoClose = false) {
            close(closeBody(code))
        }
    }
    for ((id, code) in listOf("7.13.1" to 5000, "7.13.2" to 65535)) {
        case(id, "Send close with close code $code.", Expect(emptyList(), emptyList(), CloseExpect.Informational), autoClose = false) {
            close(closeBody(code))
        }
    }
}

// ── 10 Misc ─────────────────────────────────────────────────────────────────────────────────────────────────────────

private fun MutableList<AutobahnRow>.misc() {
    // 10.1.1: a 64 KiB message the fuzzingserver fragments into frames of 1300 octets
    val payload = fill('*'.code, 65536)
    case("10.1.1", "Send a text message of 65536 octets, auto-fragmented into 1300 octet frames.", echoes(Msg(false, payload))) {
        message(payload, fragment = 1300)
    }
}

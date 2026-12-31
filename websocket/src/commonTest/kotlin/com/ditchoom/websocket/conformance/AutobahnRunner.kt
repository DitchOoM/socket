package com.ditchoom.websocket.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.websocket.Growable
import com.ditchoom.websocket.PerMessageDeflate
import com.ditchoom.websocket.Rig
import com.ditchoom.websocket.WsBoundary
import com.ditchoom.websocket.WsInflater
import com.ditchoom.websocket.WsRequest
import com.ditchoom.websocket.buffer
import com.ditchoom.websocket.narrowestWindow
import com.ditchoom.websocket.newInflater
import com.ditchoom.websocket.toBytes
import com.ditchoom.sansio.testkit.conformance.Step as KitStep

/** The first close frame the client wrote. [code] is null for an empty close payload. */
internal class ClientClose(
    val code: Int?,
    val reason: Bytes,
)

/** What the client did, as the fuzzingserver saw it. */
internal class Observed(
    /** Autobahn's `received` list: echoed messages, pongs, and the case's own timeouts, in order. */
    val events: List<Ev>,
    val clientClose: ClientClose?,
    /** The fuzzingserver sent the first close frame (`closedByMe`). */
    val serverClosedFirst: Boolean,
    /** Echoes that came with RSV1 and were inflated, and echoes that came as they were. */
    val compressedEchoes: Int = 0,
    val plainEchoes: Int = 0,
)

/** Autobahn's verdicts, as the client suite reports them. */
internal sealed interface Behavior {
    data object Ok : Behavior

    data object NonStrict : Behavior

    data object Informational : Behavior

    data class Failed(
        val why: Why,
    ) : Behavior
}

internal sealed interface Why {
    data class EventsDiffer(
        val got: List<Ev>,
        val wanted: List<Ev>,
    ) : Why

    data class WrongEndpointClosed(
        val serverClosedFirst: Boolean,
    ) : Why

    /** The client never wrote a close frame. */
    data object NoCloseFromClient : Why

    /** A compressed case: this platform must deflate what the server's window allows and send plain what it cannot. */
    data class Compression(
        val compressed: Int,
        val plain: Int,
        val wantedCompressed: Boolean,
    ) : Why

    data class WrongCode(
        val code: Int,
        val allowed: List<Int>,
    ) : Why
}

/** FNV-1a over the bytes of a message (64 bit): what a message too big to keep is compared by. */
internal const val DIGEST_BASIS: Long = -3750763034362895579L
internal const val DIGEST_PRIME: Long = 1099511628211L

private const val ROOM = 1024 * 1024

/** The most one read of the link delivers: the harness's hold bound is its default 256 KiB, a read is a quarter of it. */
private const val READ = 64 * 1024

/** One server frame as it travels (server frames are never masked). */
internal fun encode(f: Step.Frame): ByteArray {
    val n = f.payload.size
    val b0 = (if (f.fin) 0x80 else 0) or (f.rsv shl 4) or f.opcode
    val head =
        when {
            n <= 125 -> byteArrayOf(b0.toByte(), n.toByte())
            n <= 0xFFFF -> byteArrayOf(b0.toByte(), 126, (n shr 8).toByte(), n.toByte())
            else -> byteArrayOf(b0.toByte(), 127, 0, 0, 0, 0, (n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
        }
    return head + f.payload.b
}

/** What the fuzzingserver writes in one burst (between two of its waits): [closing] when a close frame is among them. */
internal class Burst(
    val frames: List<Step>,
    val closing: Boolean,
)

/** The bursts of [row], in order: burst `j` is written before wait `j`, and the last follows the last wait. A second close frame in a burst is never written (the fuzzingserver's state is no longer open). */
internal fun bursts(row: AutobahnRow): List<Burst> {
    if (row.bulk != null) return listOf(Burst(emptyList(), false))
    row.deflate?.let { return List(it.count) { Burst(emptyList(), false) } }
    val out = ArrayList<Burst>()
    var frames = ArrayList<Step>()
    var closing = false
    for (s in row.steps) {
        when (s) {
            is Step.Pause -> {
                out += Burst(frames, closing)
                frames = ArrayList()
                closing = false
            }

            is Step.Frame -> {
                if (!s.closing || !closing) {
                    frames += s
                    if (s.closing) closing = true
                }
            }

            is Step.Raw -> {
                frames += s
            }
        }
    }
    out += Burst(frames, closing)
    return out
}

private fun ByteArray.readBuffer(): ReadBuffer = buffer()

/**
 * [row] as the kit's script: each burst one read of the link (coalesced) or one read per frame, and per chop of a frame
 * the case writes in chops (framed); each of the case's waits an `advance`.
 */
internal fun scriptOf(
    row: AutobahnRow,
    framed: Boolean,
): com.ditchoom.sansio.testkit.conformance.Script =
    if (row.bulk != null) {
        bulkScript(row.bulk)
    } else if (row.deflate != null) {
        deflateScript(row.deflate)
    } else {
        textScript(row, framed)
    }

private fun textScript(
    row: AutobahnRow,
    framed: Boolean,
): com.ditchoom.sansio.testkit.conformance.Script =
    com.ditchoom.sansio.testkit.conformance.script {
        val all = bursts(row)
        all.forEachIndexed { j, burst ->
            if (framed) {
                for (f in burst.frames) {
                    val bytes = if (f is Step.Frame) encode(f) else (f as Step.Raw).bytes.b
                    val chop = (f as? Step.Frame)?.chop
                    if (chop == null || bytes.size <= chop) {
                        peer(bytes.readBuffer())
                    } else {
                        var from = 0
                        while (from < bytes.size) {
                            peer(bytes.copyOfRange(from, minOf(bytes.size, from + chop)).readBuffer())
                            from += chop
                        }
                    }
                }
            } else if (burst.frames.isNotEmpty()) {
                val parts = burst.frames.map { if (it is Step.Frame) encode(it) else (it as Step.Raw).bytes.b }
                val whole = ByteArray(parts.sumOf { it.size })
                var at = 0
                for (p in parts) {
                    p.copyInto(whole, at)
                    at += p.size
                }
                peer(whole.readBuffer())
            }
            if (j < all.size - 1) advance(WAIT)
        }
    }

internal val WAIT = kotlin.time.Duration.parse("1ms")

/** Runs [row] against a fresh client carrier, the kit's [played] steps being what the link delivers. */
internal fun runRow(
    row: AutobahnRow,
    played: List<KitStep>,
): Observed = RowRun(row, played).execute()

private class RowRun(
    val row: AutobahnRow,
    val played: List<KitStep>,
) {
    // AtMark: an echo longer than the room the carrier lends goes out in pieces of one message (the Recorder echoes in pieces)
    private val rig = openRig(row)
    private val events = ArrayList<Ev>()
    private var clientClose: ClientClose? = null
    private var serverClosed = false
    private var serverClosedFirst = false
    private var assembling: Boolean? = null
    private var assembled = ByteArray(0)
    private var assembledSize = 0

    init {
        rig.above.kindOf = { rig.carrier.receiving }
        rig.above.decodeText = false
        rig.above.echoing = { kind -> rig.carrier.sending(kind) }
    }

    private fun isOpen() = !serverClosed && clientClose == null

    fun execute(): Observed {
        val bursts = bursts(row)
        val pauses = row.steps.filterIsInstance<Step.Pause>() + List(maxOf(0, (row.deflate?.count ?: 1) - 1)) { Step.Pause(null) }
        var wait = 0
        var begun = -1
        var aborted = false
        for (step in played) {
            when (step) {
                is KitStep.Peer -> {
                    if (begun != wait) {
                        begun = wait
                        if (bursts[wait].closing) {
                            serverClosed = true
                            if (clientClose == null) serverClosedFirst = true
                        }
                    }
                    feed(step.bytes)
                }

                is KitStep.Advance -> {
                    settle()
                    autoClose()
                    if (!isOpen()) {
                        aborted = true
                        break
                    }
                    pauses[wait].tag?.let { events += Ev.Timeout(it) }
                    wait++
                }

                else -> {
                    throw IllegalStateException("an Autobahn script has no $step")
                }
            }
        }
        settle()
        if (!aborted) {
            autoClose()
            if (row.tail == Tail.CloseAfter && isOpen()) {
                serverClosed = true
                serverClosedFirst = true
                feed(encode(Step.Frame(8)))
            }
        }
        if (!rig.h.isEnded) rig.h.finish()
        drain()
        rig.h.assertNothingKept()
        return Observed(events.toList(), clientClose, serverClosedFirst, compressedEchoes, plainEchoes)
    }

    /** `Case.finishWhenDone`: once the client's events are all of what was expected, the fuzzingserver closes. */
    private fun autoClose() {
        if (!row.autoClose || !isOpen() || events.all { it is Ev.Timeout }) return
        val close = row.expect.close as? CloseExpect.Required ?: return
        if (!close.closedByMe || events != row.expect.ok || row.expect.nonStrict.any { events != it }) return
        serverClosed = true
        serverClosedFirst = true
        val code = close.codes.first()
        feed(encode(Step.Frame(8, Bytes(byteArrayOf((code shr 8).toByte(), code.toByte())))))
    }

    /** A link never delivers more than one read of its buffer, whatever the script cut. */
    private fun feed(bytes: ReadBuffer) {
        while (bytes.remaining() > 0) {
            val n = minOf(READ, bytes.remaining())
            val read = bytes.slice()
            read.setLimit(read.position() + n)
            bytes.position(bytes.position() + n)
            if (!rig.h.isEnded) rig.h.feed(read)
            afterRead()
        }
    }

    /** A bulk message is echoed when a read's worth is waiting (a frame of 64 bytes is no reason to flush); every other row, at once. */
    private fun afterRead() {
        if (row.bulk == null || rig.above.queuedBytes >= READ) settle() else drain()
    }

    private fun feed(bytes: ByteArray) {
        var from = 0
        while (from < bytes.size) {
            val to = minOf(from + READ, bytes.size)
            val read = if (from == 0 && to == bytes.size) bytes else bytes.copyOfRange(from, to)
            if (!rig.h.isEnded) rig.feed(read)
            settle()
            from = to
        }
    }

    /** The machine above echoes every message as it arrives; whatever the client wrote is read back as the fuzzingserver would. */
    private fun settle() {
        drain()
        val above = rig.above
        var flushed = false
        // one flush writes what fits the room the carrier lends; the rest waits for the next
        // (a carrier that has ended takes no more: what is left is dropped, as a closed connection drops it)
        while (above.sends.isNotEmpty() && !rig.h.isEnded) {
            val before = above.sends.size
            rig.h.room(ROOM)
            rig.h.flush()
            drain()
            flushed = true
            if (above.sends.size >= before) break
        }
        if (flushed) {
            rig.h.room(ROOM)
            rig.h.flush()
            drain()
        }
    }

    private fun drain() {
        rig.h.room(ROOM)
        val written = rig.h.writtenBytes()
        if (written.remaining() > 0) stream.feed(written.toBytes())
    }

    private val stream =
        ClientStream(
            object : FrameSink {
                private var opcode = 0
                private var control = ByteArray(0)
                private var controlSize = 0

                override fun begin(
                    opcode: Int,
                    fin: Boolean,
                    rsv1: Boolean,
                    length: Long,
                ) {
                    this.opcode = opcode
                    finLast = fin
                    if (opcode == 1 || opcode == 2) {
                        msgRsv1 = rsv1
                        assembling = opcode == 2
                        assembledSize = 0
                        digest = DIGEST_BASIS
                        digested = 0L
                    }
                    controlSize = 0
                    if (opcode >= 8 && control.size < length) control = ByteArray(length.toInt())
                }

                override fun payload(
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ) {
                    if (opcode >= 8) {
                        bytes.copyInto(control, controlSize, offset, offset + length)
                        controlSize += length
                    } else if (row.bulk != null) {
                        var h = digest
                        for (k in offset until offset + length) h = (h xor (bytes[k].toLong() and 0xFF)) * DIGEST_PRIME
                        digest = h
                        digested += length
                    } else {
                        if (assembledSize + length >
                            assembled.size
                        ) {
                            assembled = assembled.copyOf(maxOf(assembledSize + length, assembled.size * 2))
                        }
                        bytes.copyInto(assembled, assembledSize, offset, offset + length)
                        assembledSize += length
                    }
                }

                override fun end() {
                    when (opcode) {
                        0, 1, 2 -> {
                            if (finLast) {
                                events +=
                                    if (row.deflate != null) {
                                        inflatedDigest()
                                    } else if (row.bulk != null) {
                                        Ev.Digest(assembling == true, digested, digest)
                                    } else {
                                        Ev.Msg(assembling == true, Bytes(assembled.copyOf(assembledSize)))
                                    }
                                assembling = null
                                assembledSize = 0
                            }
                        }

                        9 -> {
                            events += Ev.Ping(Bytes(control.copyOf(controlSize)))
                        }

                        10 -> {
                            events += Ev.Pong(Bytes(control.copyOf(controlSize)))
                        }

                        8 -> {
                            if (clientClose == null) {
                                val code =
                                    if (controlSize >=
                                        2
                                    ) {
                                        (control[0].toInt() and 0xFF shl 8) or (control[1].toInt() and 0xFF)
                                    } else {
                                        null
                                    }
                                clientClose = ClientClose(code, Bytes(control.copyOfRange(minOf(2, controlSize), controlSize)))
                            }
                        }
                    }
                }
            },
        )
    private var finLast = false
    private var msgRsv1 = false
    private val inflater = context(BufferFactory.managed()) { newInflater() }
    private var compressedEchoes = 0
    private var plainEchoes = 0

    /** The echo of a compressed case: inflated (as the server would) if it came with RSV1, and judged by length and hash. */
    private fun inflatedDigest(): Ev {
        val binary = assembling == true
        if (!msgRsv1) {
            plainEchoes++
            var h = DIGEST_BASIS
            for (k in 0 until assembledSize) h = (h xor (assembled[k].toLong() and 0xFF)) * DIGEST_PRIME
            return Ev.Digest(binary, assembledSize.toLong(), h)
        }
        compressedEchoes++
        val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
        val withTail = assembled.copyOf(assembledSize + 4)
        byteArrayOf(0, 0, -1, -1).copyInto(withTail, assembledSize)
        check(inflater.inflate(withTail.buffer(), out) == WsInflater.INFLATED) { "the echo does not inflate" }
        var h = DIGEST_BASIS
        for (k in 0 until out.writeAt) h = (h xor (out.buffer[k].toLong() and 0xFF)) * DIGEST_PRIME
        return Ev.Digest(binary, out.writeAt.toLong(), h)
    }

    private var digest = DIGEST_BASIS
    private var digested = 0L
}

/** Autobahn's own pass criteria for one case (`Case.onConnectionLost`), over what the client did. */
internal fun judge(
    row: AutobahnRow,
    seen: Observed,
): Behavior {
    val close = row.expect.close
    if (close !is CloseExpect.Required) return Behavior.Informational
    val strict = seen.events == row.expect.ok
    if (!strict && row.expect.nonStrict.none { seen.events == it }) return Behavior.Failed(Why.EventsDiffer(seen.events, row.expect.ok))
    if (close.closedByMe != seen.serverClosedFirst) return Behavior.Failed(Why.WrongEndpointClosed(seen.serverClosedFirst))
    val answer = seen.clientClose ?: return Behavior.Failed(Why.NoCloseFromClient)
    val code = answer.code
    if (code != null && code !in close.codes) return Behavior.Failed(Why.WrongCode(code, close.codes))
    row.deflate?.let {
        val deflates = it.clientBits >= narrowestWindow
        if ((deflates && seen.plainEchoes != 0) || (!deflates && seen.compressedEchoes != 0)) {
            return Behavior.Failed(Why.Compression(seen.compressedEchoes, seen.plainEchoes, deflates))
        }
    }
    return if (strict) Behavior.Ok else Behavior.NonStrict
}

/** The frames of [bulk] as the kit's steps, each made when asked for: a header, then the payload in its writes. */
internal fun bulkScript(bulk: Bulk): com.ditchoom.sansio.testkit.conformance.Script {
    val frame = bulk.fragment ?: bulk.length
    val full = bulk.length / frame
    val tail = bulk.length - full * frame
    val frames = full + if (tail > 0) 1 else 0

    fun writes(payload: Int): Int = if (payload == 0) 0 else (bulk.chop?.let { (payload + it - 1) / it } ?: 1)
    val fullSteps = 1 + writes(frame)
    val shared =
        com.ditchoom.buffer.BufferFactory
            .managed()
            .wrap(bulk.pattern)
    val steps =
        object : AbstractList<KitStep>() {
            override val size: Int = full * fullSteps + if (tail > 0) 1 + writes(tail) else 0

            override fun get(index: Int): KitStep {
                val inFull = index < full * fullSteps
                val f = if (inFull) index / fullSteps else full
                val part = if (inFull) index % fullSteps else index - full * fullSteps
                val length = if (inFull) frame else tail
                val start = f * frame
                val last = f == frames - 1
                if (part == 0) {
                    val opcode = if (f == 0) (if (bulk.binary) 2 else 1) else 0
                    return KitStep.Peer(encodeHeader(opcode, last, length).readBuffer())
                }
                val chop = bulk.chop ?: length
                val from = start + (part - 1) * chop
                val to = minOf(start + length, from + chop)
                shared.setLimit(bulk.pattern.size)
                shared.position(from)
                shared.setLimit(to)
                return KitStep.Peer(shared.slice())
            }
        }
    return com.ditchoom.sansio.testkit.conformance
        .Script(steps)
}

/** The bytes before a server frame's payload (server frames are never masked). */
internal fun encodeHeader(
    opcode: Int,
    fin: Boolean,
    n: Int,
): ByteArray {
    val b0 = (if (fin) 0x80 else 0) or opcode
    return when {
        n <= 125 -> byteArrayOf(b0.toByte(), n.toByte())
        n <= 0xFFFF -> byteArrayOf(b0.toByte(), 126, (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(b0.toByte(), 127, 0, 0, 0, 0, (n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }
}

/** The connection under test: open, with the compression a compressed case's 101 settles. */
private fun openRig(row: AutobahnRow): Rig {
    val request = WsRequest("example.com", "/chat").withBoundary(WsBoundary.AtMark)
    val deflate = row.deflate ?: return Rig(request).open()
    return Rig(request.withCompression(PerMessageDeflate.Default)).open("Sec-WebSocket-Extensions: ${deflate.response}\r\n")
}

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.MachineHarness

/** The machine above the carrier in tests: records whole messages and the end; writes what [sends] holds. */
internal class Recorder : Machine {
    val messages = mutableListOf<Pair<WsKind, String>>()
    val messageBytes = mutableListOf<ByteArray>()

    /** The kind of each message in [messageBytes]; [messages] also decodes the text (off for a table that never reads it). */
    val kinds = mutableListOf<WsKind>()
    var decodeText = true
    var ends = mutableListOf<Failure>()
    var finishedSeen = false
    val sends = ArrayDeque<Pair<ByteArray, Mark>>()
    var finishOnFlush = false
    var kindOf: () -> WsKind = { WsKind.Binary }
    private var partial = ByteArray(0)
    private var partialSize = 0

    /**
     * Echo as the bytes arrive, in pieces of [echoPiece] (a message of megabytes is never held): [echoing] is told the kind of each
     * message when its first bytes come, so the echo's kind is the message's. Off (null) by default.
     */
    var echoing: ((WsKind) -> Unit)? = null
    var echoPiece = 8 * 1024
    private var echoOpen = false

    /** Bytes of echo waiting in [sends]. */
    var queuedBytes = 0

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val b = input.bytes
        val n = b.remaining()
        val echo = echoing
        if (echo != null) {
            if (!echoOpen) {
                echoOpen = true
                echo(kindOf())
            }
            var left = n
            while (left > 0) {
                val piece = minOf(left, echoPiece)
                sends += b.readByteArray(piece).copyOf() to Mark.None
                queuedBytes += piece
                left -= piece
            }
            if (mark == Mark.EndOfMessage) {
                sends += ByteArray(0) to Mark.EndOfMessage
                echoOpen = false
            }
            if (mark == Mark.Finished) finishedSeen = true
            return Want.More
        }
        if (n > 0) {
            if (partialSize + n > partial.size) partial = partial.copyOf(maxOf(partialSize + n, partial.size * 2))
            val chunk = b.readByteArray(n)
            chunk.copyInto(partial, partialSize)
            partialSize += n
        }
        if (mark == Mark.EndOfMessage) {
            val bytes = partial.copyOf(partialSize)
            partialSize = 0
            messageBytes += bytes
            val kind = kindOf()
            kinds += kind
            if (decodeText) messages += kind to bytes.decodeToString()
        }
        if (mark == Mark.Finished) finishedSeen = true
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        var wrote = false
        while (sends.isNotEmpty()) {
            val (bytes, mark) = sends.first()
            val room = out.buffer()
            // what does not fit the room this flush lent waits for the next one
            if (wrote && bytes.size > room.remaining()) break
            sends.removeFirst()
            queuedBytes -= bytes.size
            room.writeBytes(bytes, 0, bytes.size)
            if (mark != Mark.None) out.cut(mark)
            wrote = true
        }
        if (finishOnFlush) {
            finishOnFlush = false
            out.cut(Mark.Finished)
        }
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        ends += end
    }
}

/** One client frame as the server reads it: unmasked. */
internal class ClientFrame(
    val fin: Boolean,
    val rsv1: Boolean,
    val opcode: Int,
    val masked: Boolean,
    val payload: ByteArray,
) {
    override fun toString(): String = "ClientFrame(fin=$fin, rsv1=$rsv1, opcode=$opcode, ${payload.size} B)"
}

/** Parses every whole client frame in [bytes]. */
internal fun parseClientFrames(bytes: ByteArray): List<ClientFrame> {
    val out = mutableListOf<ClientFrame>()
    var i = 0
    while (i + 2 <= bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val b1 = bytes[i + 1].toInt() and 0xFF
        var at = i + 2
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = ((bytes[at].toInt() and 0xFF) shl 8 or (bytes[at + 1].toInt() and 0xFF)).toLong()
            at += 2
        } else if (len == 127L) {
            len = 0
            for (k in 0 until 8) len = len shl 8 or (bytes[at + k].toLong() and 0xFF)
            at += 8
        }
        val masked = b1 and 0x80 != 0
        val mask = if (masked) bytes.copyOfRange(at, at + 4) else ByteArray(4)
        if (masked) at += 4
        val payload = ByteArray(len.toInt()) { k -> (bytes[at + k].toInt() xor mask[k and 3].toInt()).toByte() }
        out += ClientFrame(b0 and 0x80 != 0, b0 and 0x40 != 0, b0 and 0x0F, masked, payload)
        i = at + len.toInt()
    }
    return out
}

/** A server frame (unmasked unless [mask]). */
internal fun serverFrame(
    opcode: Int,
    payload: ByteArray,
    fin: Boolean = true,
    rsv1: Boolean = false,
    mask: Boolean = false,
): ByteArray {
    val head = ArrayList<Byte>()
    head += ((if (fin) 0x80 else 0) or (if (rsv1) 0x40 else 0) or opcode).toByte()
    val m = if (mask) 0x80 else 0
    when {
        payload.size <= 125 -> {
            head += (m or payload.size).toByte()
        }

        payload.size <= 65535 -> {
            head += (m or 126).toByte()
            head += (payload.size shr 8).toByte()
            head += payload.size.toByte()
        }

        else -> {
            head += (m or 127).toByte()
            for (s in 56 downTo 0 step 8) head += (payload.size.toLong() shr s).toByte()
        }
    }
    if (mask) repeat(4) { head += 0 }
    return head.toByteArray() + payload
}

internal fun closePayload(
    code: Int,
    reason: String = "",
): ByteArray = byteArrayOf((code shr 8).toByte(), code.toByte()) + reason.encodeToByteArray()

internal fun ByteArray.buffer(): ReadBuffer {
    val b: PlatformBuffer = BufferFactory.managed().allocate(size.bytes)
    b.writeBytes(this, 0, size)
    b.resetForRead()
    return b
}

/** The unread bytes as an array of their own (on JS `readByteArray` may be a view of the buffer, which a later write would change). */
internal fun ReadBuffer.toBytes(): ByteArray = readByteArray(remaining()).copyOf()

/** A carrier over a [MachineHarness], a [Recorder] above, and the server's side of the upgrade. */
internal class Rig(
    val request: WsRequest = WsRequest("example.com", "/chat"),
    maxMessageBytes: Long = Limits.Default.maxMessageBytes.inWholeBytes,
    holdBound: Int = 256 * 1024,
) {
    val above = Recorder()
    val carrier: WsCarrier =
        WsCarrier(
            above,
            request,
            WsCloseCode.Decoder,
            maxMessageBytes,
            Limits.Default.maxQueuedSendBytes.inWholeBytes,
            BufferFactory.managed(),
            SeededRandomSource(7),
            com.ditchoom.sansio.LaneWake { h.wake.wake() },
        )
    val h: MachineHarness =
        MachineHarness(
            carrier,
            com.ditchoom.sansio.testkit
                .VirtualClock(),
            holdBound,
            1024 * 1024,
        )

    /** The request the client wrote; it opens with room. */
    fun requestText(): String {
        h.room(1024 * 1024)
        return h.written()
    }

    fun response(
        request: String,
        extra: String = "",
        accept: String = context(BufferFactory.managed()) { acceptFor(keyOf(request)) },
    ): String =
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n$extra\r\n"

    /** Request written, 101 answered, room granted: the connection is open. */
    fun open(extra: String = ""): Rig {
        val req = requestText()
        h.feed(response(req, extra))
        h.room(1024 * 1024)
        return this
    }

    fun feed(bytes: ByteArray) = h.feed(bytes.buffer())

    /** Frames the client wrote since the last take. */
    fun frames(): List<ClientFrame> = parseClientFrames(h.writtenBytes().toBytes())
}

/** The `Sec-WebSocket-Key` of a written upgrade request. */
internal fun keyOf(request: String): String =
    request
        .lineSequence()
        .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
        .substringAfter(':')
        .trim()

/** A valid 101 for [request], with [extra] header lines (each ending in CRLF). */
internal fun switching(
    request: String,
    extra: String = "",
): String =
    "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
        "Sec-WebSocket-Accept: ${context(BufferFactory.managed()) { acceptFor(keyOf(request)) }}\r\n$extra\r\n"

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.testshared.FixtureBuffers
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

// The QPACK (RFC 9204) conformance machines: our decoder, and our encoder, each at its sans-io seam, driven by bytes as the
// peer's instruction stream and field sections would arrive. No coroutine, no transport: what a connection adds around
// QpackDecoder / QpackEncoder (waiting for blocked sections, writing the decoder stream) is done here inline, with the very
// classes the connection uses (QpackDecoderStream accounts what the decoder stream says; the instruction codecs frame what
// the encoder stream carries).

internal fun hexBytes(hex: String): ByteArray {
    val clean = hex.filterNot { it == ' ' || it == '\n' }
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

// Heap buffers, as the other protocols' tables use: the machine is sans-io and takes any buffer, and on Apple the platform
// buffer reads a string through a per-byte cinterop copy (buffer's MutableDataBuffer.readUtf8String), which was most of what a
// table of this many string-literal instructions cost there.
internal fun bufferOf(bytes: ByteArray): PlatformBuffer {
    val buffer = BufferFactory.managed().allocate(bytes.size.coerceAtLeast(1).bytes)
    buffer.writeBytes(bytes, 0, bytes.size)
    buffer.resetForRead()
    if (bytes.isEmpty()) buffer.setLimit(0)
    return buffer
}

internal fun hexBuffer(hex: String): PlatformBuffer = bufferOf(hexBytes(hex))

internal fun ReadBuffer.drainBytes(): ByteArray = readByteArray(remaining())

/** The hex of what [encode] writes. */
internal fun hexOf(encode: (PlatformBuffer) -> Unit): String {
    val buffer = FixtureBuffers.allocate(64.bytes)
    encode(buffer)
    buffer.resetForRead()
    return buffer.drainBytes().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
}

/** Runs [block], which suspends nowhere here (an uncontended lock, a recording write), to its end. */
internal fun <T> immediate(block: suspend () -> T): T {
    var outcome: Result<T>? = null
    block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome = it })
    return (outcome ?: error("the block suspended")).getOrThrow()
}

internal fun codeName(code: Long): String =
    when (code) {
        Http3ErrorCode.QPACK_DECOMPRESSION_FAILED -> "QPACK_DECOMPRESSION_FAILED"
        Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR -> "QPACK_ENCODER_STREAM_ERROR"
        Http3ErrorCode.QPACK_DECODER_STREAM_ERROR -> "QPACK_DECODER_STREAM_ERROR"
        Http3ErrorCode.CLOSED_CRITICAL_STREAM -> "H3_CLOSED_CRITICAL_STREAM"
        else -> "0x" + code.toString(16)
    }

/** One thing a QPACK endpoint did, in order. */
internal sealed interface QpackEvent {
    /** A field section decoded to [fields] (`name: value`). */
    data class Fields(
        val stream: Long,
        val fields: List<String>,
    ) : QpackEvent {
        override fun toString() = "Fields(S$stream $fields)"
    }

    /** A field section waits for insertions up to [requiredInsertCount]; [blockedStreams] streams wait now. */
    data class Blocked(
        val stream: Long,
        val requiredInsertCount: Long,
        val blockedStreams: Int,
    ) : QpackEvent {
        override fun toString() = "Blocked(S$stream ric=$requiredInsertCount, $blockedStreams waiting)"
    }

    /** A section that waited was read once its insertions arrived. */
    data class Resumed(
        val stream: Long,
        val fields: List<String>,
    ) : QpackEvent {
        override fun toString() = "Resumed(S$stream $fields)"
    }

    /** The decoder told the peer's encoder, on the decoder stream, [instruction] (shown as its wire hex). */
    data class Told(
        val hex: String,
    ) : QpackEvent {
        override fun toString() = "Told($hex)"
    }

    /** The peer's encoder, applying every instruction the decoder sent, knows [count] insertions received (its Known Received Count). */
    data class Known(
        val count: Long,
    ) : QpackEvent

    /** The decoder's table holds [insertCount] insertions. */
    data class Inserted(
        val insertCount: Long,
    ) : QpackEvent

    /** The encoder wrote a section for [stream] that requires [requiredInsertCount] insertions (hex of its prefix: [prefix]). */
    data class Encoded(
        val stream: Long,
        val requiredInsertCount: Long,
        val prefix: String,
    ) : QpackEvent {
        override fun toString() = "Encoded(S$stream ric=$requiredInsertCount prefix=$prefix)"
    }

    /** The encoder has [streams] streams with a section the peer has not acknowledged, and [blocked] the peer may wait on. */
    data class Outstanding(
        val streams: Int,
        val blocked: Int,
    ) : QpackEvent
}

/** How a QPACK row ended. */
internal sealed interface QpackVerdict {
    val events: List<QpackEvent>

    /** Every step ran, with these [events]. */
    data class Ran(
        override val events: List<QpackEvent>,
    ) : QpackVerdict

    /** The endpoint ended the connection with [code] for [rule] (the violation's own name), after [events]. */
    data class Refused(
        val code: Long,
        val rule: String,
        override val events: List<QpackEvent>,
    ) : QpackVerdict {
        override fun toString() = "Refused(${codeName(code)}, $rule, after $events)"
    }
}

/** One step of a row's plan. */
internal sealed interface QpackOp {
    /** Decoder: the field section [hex] arrives on request stream [stream]. */
    data class Section(
        val stream: Long,
        val hex: String,
    ) : QpackOp

    /** Decoder: the row's script is the whole encoder stream, delivered here (its end is the stream's end). */
    data object EncoderStream : QpackOp

    /** Decoder: request stream [stream] is abandoned (reset): its blocked section never resumes. */
    data class Cancel(
        val stream: Long,
    ) : QpackOp

    /** Encoder: the table capacity is set to [bytes] (RFC 9204 4.3.1). */
    data class Capacity(
        val bytes: Long,
    ) : QpackOp

    /** Encoder: [fields] are encoded for request stream [stream]; their insertions go out on the encoder stream. */
    data class Encode(
        val stream: Long,
        val fields: List<Pair<String, String>>,
    ) : QpackOp

    /** Encoder: the row's script is the whole decoder stream, delivered here. */
    data object DecoderStream : QpackOp
}

private const val MAX_INSTRUCTION_BYTES = MAX_RECEIVED_FRAME_BYTES

/** The bytes of an instruction stream received so far and not yet consumed: instructions are framed across any cut. */
private class InstructionStream<T>(
    private val qpackStream: QpackStream,
    private val peek: (StreamProcessor) -> FrameSize,
    private val read: (ReadBuffer) -> T,
) {
    private var held = ByteArray(0)

    val leftover: Int get() = held.size

    /** Appends [piece] and answers each instruction it completes, in order, to [apply]; a refused one throws. */
    fun feed(
        piece: ReadBuffer,
        apply: (T) -> Unit,
    ) {
        held += piece.drainBytes()
        val detector =
            object : FrameDetector {
                override fun frameSize(
                    stream: StreamProcessor,
                    baseOffset: Int,
                ): FrameSize = peek(stream)
            }
        val decoder =
            object : Decoder<T> {
                override fun decode(
                    buffer: ReadBuffer,
                    context: DecodeContext,
                ): T = read(buffer)
            }
        val view = bufferOf(held)
        while (view.hasRemaining()) {
            when (val framed = frameAt(view, decoder, detector, MAX_INSTRUCTION_BYTES)) {
                is HeldFrame.Partial -> break
                is HeldFrame.Refused -> {
                    held = ByteArray(0)
                    throw Http3StreamException(violationOf(framed.failure))
                }
                is HeldFrame.Whole -> apply(framed.value)
            }
        }
        held = if (view.hasRemaining()) view.drainBytes() else ByteArray(0)
    }

    /** The stream ended: what is held is a cut instruction, which closes a critical stream. */
    fun end() {
        if (held.isNotEmpty()) throw Http3StreamException(Http3Violation.Qpack.QpackInstructionTruncated(qpackStream))
    }

    private fun violationOf(failure: QuicFrameFailure): Http3Violation =
        when (failure) {
            is QuicFrameFailure.Oversized ->
                Http3Violation.Qpack.QpackInstructionOverReadBound(
                    qpackStream,
                    failure.declaredBytes,
                    failure.capBytes,
                )
            is QuicFrameFailure.Unsized ->
                Http3Violation.Qpack.QpackInstructionOverReadBound(
                    qpackStream,
                    failure.capBytes,
                    failure.capBytes,
                )
            is QuicFrameFailure.Rejected ->
                when (val v = (failure.rejection as? Http3StreamException)?.violation) {
                    is Http3Violation.Abuse.FrameOverReadBound ->
                        Http3Violation.Qpack.QpackInstructionOverReadBound(qpackStream, v.declaredBytes, v.boundBytes)
                    null -> Http3Violation.Qpack.MalformedQpackInstruction(qpackStream, failure.rejection)
                    else -> v
                }
            else -> Http3Violation.Qpack.MalformedQpackInstruction(qpackStream)
        }
}

private fun ruleOf(violation: Http3Violation): String = violation::class.simpleName ?: "violation"

private fun refusal(
    e: Throwable,
    events: List<QpackEvent>,
): QpackVerdict.Refused {
    val violation =
        when {
            e is Http3StreamException -> e.violation
            else -> throw e
        }
    return QpackVerdict.Refused(violation.errorCode, ruleOf(violation), events)
}

private fun QpackHeaderField.line() = "$name: $value"

private fun hexOfInstruction(instruction: QpackDecoderInstruction) = hexOf { QpackDecoderInstructionCodec.encode(it, instruction) }

private fun hexOfInstruction(instruction: QpackEncoderInstruction) = hexOf { QpackEncoderInstructionCodec.encode(it, instruction) }

/**
 * Our QPACK decoder as one connection runs it: the peer's encoder stream is framed and applied instruction by instruction,
 * its field sections are decoded (a section the table cannot serve yet waits, and is read when the insertions arrive), and
 * what the peer's encoder is owed goes out on the decoder stream through [QpackDecoderStream].
 */
internal class QpackDecoderMachine(
    maxCapacity: Long,
    maxBlockedStreams: Long,
) {
    val events = ArrayList<QpackEvent>()
    private val decoder = QpackDecoder(maxCapacity, maxBlockedStreams = maxBlockedStreams)
    private val decoderStream = RecordingQpackDecoderStream()
    private var toldSoFar = 0
    private var known = 0L
    private val encoderStream =
        InstructionStream(
            QpackStream.ENCODER,
            { QpackEncoderInstructionCodec.peekLength(it, 0, MAX_INSTRUCTION_BYTES) },
            { QpackEncoderInstructionCodec.decode(it, null) },
        )

    private class Parked(
        val stream: Long,
        val blocked: QpackSectionRead.Blocked,
        val section: ReadBuffer,
    )

    private val parked = ArrayList<Parked>()

    val insertCount: Long get() = decoder.insertCount.value

    val waiting: Int get() = decoder.blockedStreams

    /** Sections still waiting for insertions that never came. */
    val parkedSections: Int get() = parked.size

    /** A field section arrives on [stream]. */
    fun section(
        stream: Long,
        section: ReadBuffer,
    ) {
        when (val read = decoder.read(section, null)) {
            is QpackSectionRead.Blocked -> {
                parked += Parked(stream, read, section)
                events += QpackEvent.Blocked(stream, read.requiredInsertCount.value, decoder.blockedStreams)
            }
            is QpackSectionRead.Read -> finish(stream, read, resumed = false)
        }
    }

    private fun finish(
        stream: Long,
        read: QpackSectionRead.Read,
        resumed: Boolean,
    ) {
        val id = Http3StreamId(stream)
        when (read) {
            is QpackSectionRead.Fields -> {
                val lines = read.fields.map { it.line() }
                events += if (resumed) QpackEvent.Resumed(stream, lines) else QpackEvent.Fields(stream, lines)
                if (read.requiredInsertCount > InsertCount.ZERO) {
                    immediate { decoderStream.acknowledgeSection(StreamSections(id), read.requiredInsertCount) }
                    known = maxOf(known, read.requiredInsertCount.value)
                }
            }
            is QpackSectionRead.TooLarge -> {
                if (read.requiredInsertCount > InsertCount.ZERO) decoderStream.abandoned(StreamSections(id))
                throw Http3StreamException(read.violation)
            }
        }
        drainTold()
    }

    /** One piece of the peer's encoder stream arrives. */
    fun encoderStream(piece: ReadBuffer) {
        encoderStream.feed(piece) { instruction ->
            decoder.receive(instruction)
            immediate { decoderStream.reportInsertsUpTo(decoder.insertCount) }
            drainTold()
            resumeParked()
        }
    }

    /** The peer's encoder stream ended. */
    fun encoderStreamEnds() {
        encoderStream.end()
        events += QpackEvent.Inserted(decoder.insertCount.value)
    }

    private fun resumeParked() {
        val ready = parked.filter { it.blocked.requiredInsertCount <= decoder.insertCount }
        for (p in ready) {
            parked.remove(p)
            decoder.unblocked()
            finish(p.stream, decoder.resume(p.blocked, p.section, null), resumed = true)
        }
    }

    /** Request stream [stream] was abandoned: a waiting section gives up its place, and the encoder is told (RFC 9204 4.4.2). */
    fun cancel(stream: Long) {
        parked.firstOrNull { it.stream == stream }?.let {
            parked.remove(it)
            decoder.unblocked()
        }
        decoderStream.abandoned(StreamSections(Http3StreamId(stream)))
        drainTold()
    }

    private fun drainTold() {
        while (toldSoFar < decoderStream.written.size) {
            when (val instruction = decoderStream.written[toldSoFar++]) {
                // What the encoder is owed is the count, not when it is told: an increment is not an event, it is checked to be
                // one a conforming encoder accepts (RFC 9204 4.4.3: more than zero, and not past the insertions made).
                is QpackDecoderInstruction.InsertCountIncrement -> {
                    val by = instruction.increment.value
                    check(by > 0 && known + by <= decoder.insertCount.value) {
                        "the decoder sent an Insert Count Increment of $by with $known known of ${decoder.insertCount.value} inserted"
                    }
                    known += by
                }
                else -> events += QpackEvent.Told(hexOfInstruction(instruction))
            }
        }
    }

    /** Runs [plan] with [encoderBytes] (the pieces of the encoder stream, cut however the split says) at its [QpackOp.EncoderStream]. */
    fun run(
        plan: List<QpackOp>,
        encoderBytes: List<ReadBuffer>,
    ): QpackVerdict =
        try {
            for (op in plan) {
                when (op) {
                    is QpackOp.Section -> section(op.stream, hexBuffer(op.hex))
                    QpackOp.EncoderStream -> {
                        for (piece in encoderBytes) encoderStream(piece)
                        encoderStreamEnds()
                    }
                    is QpackOp.Cancel -> cancel(op.stream)
                    else -> error("not a decoder step: $op")
                }
            }
            events += QpackEvent.Known(known)
            QpackVerdict.Ran(events)
        } catch (e: Throwable) {
            refusal(e, events.toList())
        }
}

/**
 * Our QPACK encoder as one connection runs it: it encodes, its insertions go out on the encoder stream, and the peer's
 * decoder stream is framed and applied instruction by instruction.
 */
internal class QpackEncoderMachine(
    peerMaxCapacity: Long,
    peerMaxBlockedStreams: Long,
) {
    val events = ArrayList<QpackEvent>()
    private val encoder = QpackEncoder(peerMaxCapacity.bytes, peerMaxBlockedStreams)
    private val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = FixtureBuffers)
    private val decoderStream =
        InstructionStream(
            QpackStream.DECODER,
            { QpackDecoderInstructionCodec.peekLength(it, 0) },
            { QpackDecoderInstructionCodec.decode(it) },
        )

    // The instructions an encoder chooses to send (Huffman or not, which entries to insert) are its own policy: a row holds the
    // section it writes and what the decoder stream does to its bookkeeping, and the round-trip and real-decoder checks hold
    // what it sent.
    private fun flush() = encoder.sendInstructions { }

    fun capacity(bytes: Long) {
        encoder.setCapacity(bytes.bytes)
        flush()
    }

    fun encode(
        stream: Long,
        fields: List<Pair<String, String>>,
    ) {
        val section = encoder.encodeSection(fields.map { (n, v) -> QpackHeaderField(n, v) }, Http3StreamId(stream), pool)
        flush()
        val payload = section.payload
        val prefix = payload.drainBytes().take(2).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        events += QpackEvent.Encoded(stream, section.outstanding.requiredInsertCount.value, prefix)
    }

    fun decoderStream(piece: ReadBuffer) = decoderStream.feed(piece) { encoder.receive(it) }

    fun run(
        plan: List<QpackOp>,
        decoderBytes: List<ReadBuffer>,
    ): QpackVerdict =
        try {
            for (op in plan) {
                when (op) {
                    is QpackOp.Capacity -> capacity(op.bytes)
                    is QpackOp.Encode -> encode(op.stream, op.fields)
                    QpackOp.DecoderStream -> {
                        for (piece in decoderBytes) decoderStream(piece)
                        decoderStream.end()
                        events += QpackEvent.Outstanding(encoder.outstandingStreams, encoder.blockedStreams)
                    }
                    else -> error("not an encoder step: $op")
                }
            }
            QpackVerdict.Ran(events)
        } catch (e: Throwable) {
            refusal(e, events.toList())
        }
}

/** A field line as `name: value` text, for expected rows. */
internal fun lines(vararg fields: Pair<String, String>): List<String> = fields.map { (n, v) -> "$n: $v" }

/** The text of a value buffer, for the qif comparison. */
internal fun ReadBuffer.text(): String = readText(remaining())

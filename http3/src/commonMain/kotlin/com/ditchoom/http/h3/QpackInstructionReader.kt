@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.ReceivedFrame
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.WaitEnd
import kotlinx.coroutines.yield
import kotlin.time.Duration

/**
 * Reads a QPACK instruction stream (RFC 9204 §4.3 / §4.4) one instruction at a time. Instructions are packed
 * back-to-back with no length framing: each is received whole in the stream's own buffer, its end found by the
 * instruction codec's `peekLength`, and decoded there into an owned value.
 *
 * A malformed instruction is a connection error of this [QpackStream] (RFC 9204 §4.2), and the stream is stopped.
 */
internal class QpackInstructionReader<T> private constructor(
    private val stream: H3Stream,
    private val qpackStream: QpackStream,
    private val instructions: Instructions<T>,
) {
    /** An instruction gives nobody anything, and a peer may send any number of them. */
    private val read = IgnoredInput(stream.clock)

    /** The next complete instruction, or null once the stream cleanly ends between instructions. */
    suspend fun next(): T? {
        if (read.next() == BeforeReading.OthersTurn) yield()
        val got = stream.reading { stream.receiveNext(instructions, instructions, MAX_RECEIVED_FRAME_BYTES.bytes, WaitEnd.Never) }
        return when (got) {
            is ReceivedFrame -> {
                val value = got.value
                stream.receiveDone()
                read.discard(INSTRUCTION_BYTES)
                value
            }
            ScopedRead.End.PeerFinished -> null
            is ScopedRead.End -> throw cutOff(got)
            // Part of an instruction came before the end.
            is ScopedRead.EndedShort -> throw cutOff(got.end)
            ScopedRead.DeadlinePassed -> throw stream.readDeadlinePassed(Duration.INFINITE)
            is ScopedRead.Broken -> throw Http3StreamException(broken(got.failure))
        }
    }

    /** What [end] makes of a stream it met inside an instruction, or that may not end so anywhere. */
    private fun cutOff(end: ScopedRead.End): Exception =
        when (end) {
            ScopedRead.End.PeerFinished -> Http3StreamException(Http3Violation.Qpack.QpackInstructionTruncated(qpackStream))
            // A QPACK encoder/decoder stream is critical; the peer resetting it is fatal (§4.2).
            is ScopedRead.End.PeerReset -> Http3StreamException(Http3Violation.Streams.QpackStreamReset(end.code.value))
            is ScopedRead.End.ConnectionEnded -> Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(end.end))
        }

    private fun broken(failure: QuicFrameFailure): Http3Violation =
        when (failure) {
            is QuicFrameFailure.Truncated -> Http3Violation.Qpack.QpackInstructionTruncated(qpackStream)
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
            // An instruction over the read bound, the buffer layer's DecodeException, or a platform-specific buffer or
            // decoding error, all from the wire.
            is QuicFrameFailure.Rejected ->
                when (val v = (failure.rejection as? Http3StreamException)?.violation) {
                    // The instruction codec's peek knows no stream: its bound is the stream's own error here (RFC 9204 §7.4).
                    is Http3Violation.Abuse.FrameOverReadBound ->
                        Http3Violation.Qpack.QpackInstructionOverReadBound(qpackStream, v.declaredBytes, v.boundBytes)
                    null -> Http3Violation.Qpack.MalformedQpackInstruction(qpackStream, failure.rejection)
                    else -> v
                }
            // HTTP/3's own bounds are within what a stream holds, so BoundOutOfRange is not met here.
            QuicFrameFailure.Unframed, is QuicFrameFailure.BoundOutOfRange -> Http3Violation.Qpack.MalformedQpackInstruction(qpackStream)
        }

    /** One direction's instructions: where each ends, and the owned value it decodes to. */
    private class Instructions<T>(
        private val peek: (StreamProcessor) -> FrameSize,
        private val read: (ReadBuffer) -> T,
    ) : Decoder<T>,
        FrameDetector {
        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize = peek(stream)

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): T = read(buffer)
    }

    companion object {
        /** What one instruction counts for: the work of it, more than its bytes, of which it has a few. */
        private const val INSTRUCTION_BYTES = 48

        /**
         * Reader for the peer's QPACK **encoder** stream (its instructions drive our decoder); [scratchPool] backs
         * Huffman string decoding.
         */
        fun encoder(
            stream: H3Stream,
            scratchPool: BufferPool,
        ): QpackInstructionReader<QpackEncoderInstruction> =
            QpackInstructionReader(
                stream,
                QpackStream.ENCODER,
                Instructions({
                    QpackEncoderInstructionCodec.peekLength(it, 0, MAX_RECEIVED_FRAME_BYTES)
                }, { QpackEncoderInstructionCodec.decode(it, scratchPool) }),
            )

        /** Reader for the peer's QPACK **decoder** stream (its instructions drive our encoder). */
        fun decoder(stream: H3Stream): QpackInstructionReader<QpackDecoderInstruction> =
            QpackInstructionReader(
                stream,
                QpackStream.DECODER,
                Instructions({ QpackDecoderInstructionCodec.peekLength(it, 0) }, { QpackDecoderInstructionCodec.decode(it) }),
            )
    }
}

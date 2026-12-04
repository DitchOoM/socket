package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.socket.http3.codec.Http3StreamException
import com.ditchoom.socket.http3.codec.Http3Violation
import com.ditchoom.socket.http3.codec.MAX_RECEIVED_FRAME_BYTES
import com.ditchoom.socket.http3.codec.QpackDecoderInstruction
import com.ditchoom.socket.http3.codec.QpackDecoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackEncoderInstruction
import com.ditchoom.socket.http3.codec.QpackEncoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackStream
import com.ditchoom.socket.quic.QuicFrameFailure
import com.ditchoom.socket.quic.ReceivedFrame
import com.ditchoom.socket.quic.ScopedRead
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
    /** The next complete instruction, or null once the stream cleanly ends between instructions. */
    suspend fun next(timeout: Duration = Duration.INFINITE): T? {
        val got = stream.reading { stream.receiveNext(instructions, instructions, MAX_RECEIVED_FRAME_BYTES, timeout) }
        return when (got) {
            is ReceivedFrame -> {
                val value = got.value
                stream.receiveDone()
                value
            }
            ScopedRead.End.PeerFinished -> null
            // A QPACK encoder/decoder stream is critical; the peer resetting it is fatal (§4.2).
            is ScopedRead.End.PeerReset -> throw Http3StreamException(Http3Violation.QpackStreamReset(got.code.value))
            is ScopedRead.End.ConnectionEnded -> throw Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(got.end))
            ScopedRead.DeadlinePassed -> throw stream.readDeadlinePassed(timeout)
            is ScopedRead.Broken -> throw Http3StreamException(broken(got.failure))
        }
    }

    private fun broken(failure: QuicFrameFailure): Http3Violation =
        when (failure) {
            is QuicFrameFailure.Truncated -> Http3Violation.QpackInstructionTruncated(qpackStream)
            is QuicFrameFailure.Oversized -> Http3Violation.FrameOverReadBound(failure.declaredBytes, failure.capBytes.toInt())
            is QuicFrameFailure.Unsized -> Http3Violation.FrameOverReadBound(failure.capBytes, failure.capBytes.toInt())
            // An instruction over the read bound, the buffer layer's DecodeException, or a platform-specific buffer or
            // decoding error, all from the wire.
            is QuicFrameFailure.Rejected ->
                (failure.rejection as? Http3StreamException)?.violation
                    ?: Http3Violation.MalformedQpackInstruction(qpackStream, failure.rejection)
            // HTTP/3's own bounds are within what a stream holds, so BoundOutOfRange is not met here.
            QuicFrameFailure.Unframed, is QuicFrameFailure.BoundOutOfRange -> Http3Violation.MalformedQpackInstruction(qpackStream)
        }

    /** One direction's instructions: where each ends, and the owned value it decodes to. */
    private class Instructions<T>(
        private val peek: (StreamProcessor) -> PeekResult,
        private val read: (ReadBuffer) -> T,
    ) : Decoder<T>,
        FrameDetector {
        override fun peekFrameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): PeekResult = peek(stream)

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): T = read(buffer)
    }

    companion object {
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

package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.http3.codec.Http3Frame
import com.ditchoom.socket.http3.codec.QpackDecoderInstruction
import com.ditchoom.socket.http3.codec.QpackDecoderInstructionEncoder
import com.ditchoom.socket.http3.codec.QpackDecoderStream
import com.ditchoom.socket.http3.codec.QpackEncoderInstruction
import com.ditchoom.socket.http3.codec.QpackEncoderInstructionEncoder
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.quic.SendEnd
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one place HTTP/3 puts bytes on a stream. Each shape this layer sends (a frame, a body's DATA frames, a stream-type
 * prefix, a push-stream header, a QPACK instruction) is one [H3Stream.send] of a value with its encoder, which writes it
 * straight into QUIC's send queue, all of it or none. Nothing is staged in a buffer of HTTP/3's own.
 *
 * Not thread-safe by itself: a stream has one sender at a time. The QPACK **encoder** stream's writes take their owner's
 * [Mutex]; the QPACK **decoder** stream's are serialized by [QpackDecoderStream], which owns its lock together with the
 * accounting ordered against it.
 */
internal object Http3StreamWriter {
    /** Sends [frame]; with [SendEnd.Finish] the stream's FIN leaves with its last bytes. */
    suspend fun writeFrame(
        stream: H3Stream,
        frame: Http3Frame,
        end: SendEnd = SendEnd.More,
    ) = stream.send(frame, Http3FrameEncoder, end)

    /**
     * Sends [body]'s remaining bytes as DATA frames of at most [MAX_DATA_PIECE] bytes, each encoded by [piece] from the
     * body's own memory, which is never moved. With [SendEnd.Finish] the FIN leaves with the last frame; an empty body
     * sends no frame, only that FIN.
     */
    suspend fun writeBody(
        stream: H3Stream,
        body: ReadBuffer,
        piece: Http3DataPiece,
        end: SendEnd,
    ) {
        val total = body.remaining()
        // Each way out is the one suspension of its own function, called in tail position: this function keeps no state
        // across a suspension, so a body of one frame (nearly all of them) is sent with no continuation of its own. A
        // function with the loop below inline would allocate its continuation on every call, on a runtime with no
        // escape analysis (C1, ART, Kotlin/Native) too.
        if (total == 0) return finishOnly(stream, end)
        if (total <= MAX_DATA_PIECE) return sendPiece(stream, body, piece, 0, total, end)
        return writePieces(stream, body, piece, total, end)
    }

    private suspend fun finishOnly(
        stream: H3Stream,
        end: SendEnd,
    ) {
        if (end == SendEnd.Finish) stream.finish()
    }

    private suspend fun sendPiece(
        stream: H3Stream,
        body: ReadBuffer,
        piece: Http3DataPiece,
        offset: Int,
        length: Int,
        end: SendEnd,
    ) {
        piece.offset = offset
        piece.length = length
        stream.send(body, piece, end)
    }

    private suspend fun writePieces(
        stream: H3Stream,
        body: ReadBuffer,
        piece: Http3DataPiece,
        total: Int,
        end: SendEnd,
    ) {
        var offset = 0
        while (offset < total) {
            val length = minOf(MAX_DATA_PIECE, total - offset)
            val at = offset
            offset += length
            sendPiece(stream, body, piece, at, length, if (offset == total) end else SendEnd.More)
        }
    }

    /** Sends a unidirectional stream's type (RFC 9114 §6.2) as its first bytes. */
    suspend fun writeStreamType(
        stream: H3Stream,
        type: Long,
    ) = stream.send(type, VarIntCodec)

    /** Sends a push stream's header (RFC 9114 §4.6): its type, then [pushId]. */
    suspend fun writePushStreamHeader(
        stream: H3Stream,
        pushId: Long,
    ) = stream.send(pushId, PushStreamHeader)

    /** Sends one QPACK encoder-stream instruction (RFC 9204 §4.3) under [mutex]. */
    suspend fun writeEncoderInstruction(
        stream: H3Stream,
        mutex: Mutex,
        instruction: QpackEncoderInstruction,
    ) = mutex.withLock { stream.send(instruction, QpackEncoderInstructionEncoder) }

    /**
     * Sends one QPACK decoder-stream instruction (RFC 9204 §4.4). No lock here: [QpackDecoderStream] holds it, with the
     * acknowledgment accounting that must be ordered with the send.
     */
    suspend fun writeDecoderInstruction(
        stream: H3Stream,
        instruction: QpackDecoderInstruction,
    ) = stream.send(instruction, QpackDecoderInstructionEncoder)

    /** The most body bytes one DATA frame carries: a frame never needs a send-queue chunk of its own. */
    const val MAX_DATA_PIECE = 16 * 1024
}

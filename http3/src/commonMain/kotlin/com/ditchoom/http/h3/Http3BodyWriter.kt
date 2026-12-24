@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.MessageTurn
import com.ditchoom.quic.SendEnd
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException

/**
 * The DATA frames of one body, a request's or a response's, one write call at a time: a call may take several frames, so the next call and the
 * finish wait until all of it went. A call that is cancelled with a part of it sent resets the sending direction, and what comes after it is
 * told so: the peer never reads a part as the whole.
 */
internal class Http3BodyWriter(
    private val stream: H3Stream,
) {
    private enum class Body { Whole, Cut }

    private val turn = MessageTurn()

    // Aimed by whoever has the turn.
    private val piece = Http3DataPiece()

    @Volatile
    private var body = Body.Whole

    /** Whether a write was cut: the direction was reset, so there is no finish. */
    val isCut: Boolean get() = body == Body.Cut

    /** Sends [chunk]'s remaining bytes. It is read in place and never moved. */
    suspend fun write(chunk: ReadBuffer) {
        // One frame that QUIC takes at once needs no frame of this function: nearly every write.
        if (!sentAtOnce(chunk)) inTurn { frames(chunk, first = true) }
    }

    /** Sends the remaining bytes of all [chunks] as one write. */
    suspend fun write(chunks: List<ReadBuffer>) =
        inTurn {
            for (i in chunks.indices) frames(chunks[i], first = i == 0)
        }

    /** Runs [finish] after every write before it, with none beside it. */
    suspend inline fun <T> finishing(finish: () -> T): T = turn.holding(finish)

    private fun sentAtOnce(chunk: ReadBuffer): Boolean {
        val length = chunk.remaining()
        if (length > Http3StreamWriter.MAX_DATA_PIECE || !turn.tryTake()) return false
        try {
            if (isCut) return false
            if (length == 0) return true
            piece.offset = 0
            piece.length = length
            return stream.sentAtOnce(chunk, piece)
        } finally {
            turn.give()
        }
    }

    private suspend inline fun inTurn(send: () -> Unit) =
        turn.holding {
            if (isCut) throw Http3TransportException(Http3TransportFailure.Gone.WriteCut(stream.streamId.toHttp3StreamId()))
            send()
        }

    private suspend fun frames(
        chunk: ReadBuffer,
        first: Boolean,
    ) {
        piece.offset = 0
        try {
            Http3StreamWriter.writeBody(stream, chunk, piece, SendEnd.More)
        } catch (cancelled: CancellationException) {
            // A frame goes whole or not at all, so the one that waited is not out; the ones before it are.
            if (!first || piece.offset > 0) {
                body = Body.Cut
                stream.resetSending(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
            }
            throw cancelled
        }
    }
}

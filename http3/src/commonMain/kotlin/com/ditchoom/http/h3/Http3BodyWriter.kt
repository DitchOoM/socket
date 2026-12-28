@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.MessageTurn
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * The DATA frames of one body, a request's or a response's, one write call at a time: a call may take several frames, so the next call and the
 * finish wait until all of it went. A call that is cancelled, or whose bound passes, with a part of it sent resets the sending direction, and
 * what comes after it is told so: the peer never reads a part as the whole.
 *
 * A call waits as long as it says itself: for its turn and its first frame together, then for each frame after the one before it went, as a
 * write on a QUIC stream counts. With none of it sent the stream is as it was.
 *
 * Each chunk is read in place. Its position moves past the DATA frames that went ([went]): to its limit when the write returns, and to the
 * first frame that did not go when the write throws.
 */
internal open class Http3BodyWriter(
    private val stream: H3Stream,
) {
    sealed interface Body {
        data object Whole : Body

        /** Nothing more goes: this side reset it after a part, or the peer stopped it, as [end] says. */
        class Over(
            val end: EndOfBody,
        ) : Body
    }

    /** What ended a body before its finish. */
    sealed interface EndOfBody {
        data object Cut : EndOfBody

        class StoppedByPeer(
            val code: QuicAppErrorCode,
        ) : EndOfBody
    }

    private val turn = MessageTurn()

    // Aimed by whoever has the turn.
    private val piece = Http3DataPiece()

    @Volatile
    private var body: Body = Body.Whole

    /** Runs [then] when the body ended before its finish: there is none to come. */
    inline fun ifEnded(then: (EndOfBody) -> Unit) {
        val now = body
        if (now is Body.Over) then(now.end)
    }

    /** Sends [chunk]'s remaining bytes, waiting no longer than [wait], and moves past them. */
    suspend fun write(
        chunk: ReadBuffer,
        wait: Duration,
    ) {
        // One frame that QUIC takes at once, as nearly every write is, makes no continuation: the wait is a function of its own, called last.
        if (!sentAtOnce(chunk)) writeWaiting(chunk, wait)
    }

    private suspend fun writeWaiting(
        chunk: ReadBuffer,
        wait: Duration,
    ) = inTurn(wait) { frames(chunk, before = 0, it, wait) }

    /** Sends the remaining bytes of all [chunks] as one write, waiting as [write] of one does. */
    suspend fun write(
        chunks: List<ReadBuffer>,
        wait: Duration,
    ) = inTurn(wait) { left ->
        var before = 0L
        for (i in chunks.indices) {
            val size = chunks[i].remaining()
            frames(chunks[i], before, if (before == 0L) left else wait, wait)
            before += size
        }
    }

    /** Runs [finish] after every write before it, with none beside it. */
    suspend inline fun <T> finishing(finish: () -> T): T = turn.holding(finish)

    /** The next [bytes] of [chunk] went. */
    protected open fun went(
        chunk: ReadBuffer,
        bytes: Int,
    ) = chunk.position(chunk.position() + bytes)

    private fun sentAtOnce(chunk: ReadBuffer): Boolean {
        val length = chunk.remaining()
        if (length > Http3StreamWriter.MAX_DATA_PIECE || !turn.tryTake()) return false
        try {
            if (body !== Body.Whole) return false
            if (length == 0) return true
            piece.offset = 0
            piece.length = length
            if (!stream.sentAtOnce(chunk, piece)) return false
            went(chunk, length)
            return true
        } finally {
            turn.give()
        }
    }

    /** Runs [send] in this call's turn, with what the wait for it left of [wait]. */
    private suspend inline fun inTurn(
        wait: Duration,
        send: (Duration) -> Unit,
    ) {
        val left = turn.take(wait, stream.clock)
        if (left == MessageTurn.PASSED) throw passed(0)
        try {
            ifEnded { throw Http3TransportException(failureOf(it)) }
            send(left)
        } finally {
            turn.give()
        }
    }

    private fun failureOf(end: EndOfBody): Http3TransportFailure =
        when (end) {
            EndOfBody.Cut -> Http3TransportFailure.Gone.WriteCut(stream.streamId.toHttp3StreamId())
            is EndOfBody.StoppedByPeer -> Http3TransportFailure.Gone.PeerStopped(stream.streamId.toHttp3StreamId(), end.code)
        }

    private fun passed(bytesTaken: Long) =
        Http3TransportException(Http3TransportFailure.Gone.WriteDeadlinePassed(stream.streamId.toHttp3StreamId(), bytesTaken))

    /** The frames of [chunk], of a call of which [before] bytes went already: the first one waits for [first], each other for [wait]. */
    private suspend fun frames(
        chunk: ReadBuffer,
        before: Long,
        first: Duration,
        wait: Duration,
    ) {
        piece.offset = 0
        try {
            Http3StreamWriter.writeBody(stream, chunk, piece, SendEnd.More, stream.waiting(first), stream.waiting(wait))
            went(chunk, chunk.remaining())
        } catch (stopped: Exception) {
            // A frame goes whole or not at all, so the one that stopped is not out; the ones before it are.
            went(chunk, piece.offset)
            throw ended(stopped, before + piece.offset)
        }
    }

    /** What a call that [stopped] with [out] bytes of it sent throws, once the body is ended if it is to be. */
    private fun ended(
        stopped: Exception,
        out: Long,
    ): Exception {
        val gaveUp =
            when (stopped) {
                is CancellationException -> true
                is Http3TransportException -> {
                    val why = stopped.failure
                    if (why is Http3TransportFailure.Gone.PeerStopped) body = Body.Over(EndOfBody.StoppedByPeer(why.code))
                    why is Http3TransportFailure.Gone.WriteDeadlinePassed
                }
                else -> false
            }
        if (!gaveUp || out == 0L) return stopped
        body = Body.Over(EndOfBody.Cut)
        stream.resetSending(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
        return if (stopped is CancellationException) stopped else passed(out)
    }
}

/** The writer of a content whose chunks stay as they were lent, position and all (`Http3RequestBody.write`). */
internal class UnmovedBodyWriter(
    stream: H3Stream,
) : Http3BodyWriter(stream) {
    override fun went(
        chunk: ReadBuffer,
        bytes: Int,
    ) = Unit
}

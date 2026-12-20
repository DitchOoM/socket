@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.message

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import kotlin.time.Duration

/**
 * The sending half of a reliable channel of messages. A message is sent whole ([send]) or as pieces ([sendPieces]); it reaches the
 * reader whole and in order, or is cut by the channel's end, and never looks whole when it is not.
 *
 * Write ownership: the caller's buffer is borrowed for the call and never freed by the channel; the caller frees it, and its
 * position has moved past what was sent, as for [com.ditchoom.io.ByteOut.write]. A channel that queues instead of transmitting copies.
 *
 * Sends are confined to one coroutine at a time: one message is under way until its last piece was sent.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface MessageOut<in K> {
    /** How long a send waits for the peer to take a piece when the call names no other policy. */
    val writePolicy: Deadline

    /** The largest message the peer accepts (RFC 8841 section 6 `a=max-message-size`; a WebSocket by option). A send over it is refused before anything goes out. */
    val peerMax: MessageLimit

    /** What the send verbs are inlined over. */
    @InternalIoApi
    val scopedMessageSends: MessageSends<K>

    /**
     * Ends our direction after everything sent: the peer reads every message and then `End.PeerFinished`; reads of this channel go
     * on. Idempotent. A message under way when it is called is cut.
     */
    suspend fun closeWrite(): Outcome<Unit>
}

/** What an engine takes to send a message, one piece at a time. */
@InternalIoApi
interface MessageSends<in K> {
    /**
     * Sends [bytes] (from position to limit, borrowed for the call: an engine that queues copies) as the next piece of the message of
     * [kind] (read on the first piece of a message), the last of it when [boundary] is [Boundary.End]. Waits at most [deadline].
     */
    suspend fun piece(
        kind: K,
        bytes: ReadBuffer,
        boundary: Boundary,
        deadline: Duration,
    ): Outcome<Unit>

    /** The message under way will never get its last piece (its sender threw): the reader must see it cut, never whole. Never suspends. */
    fun abandon()
}

/**
 * Sends [payload] as one whole message of [kind]. A message over [MessageOut.peerMax] is refused with [TooLarge] and nothing is sent. The
 * failure otherwise is the [com.ditchoom.outcome.End] the channel came to, or [com.ditchoom.outcome.DeadlinePassed].
 */
suspend fun <K> MessageOut<K>.send(
    kind: K,
    payload: ReadBuffer,
    policy: Deadline = writePolicy,
): Outcome<Unit> {
    val size = payload.remaining().toLong()
    if (!peerMax.admits(size)) return Outcome.failed(tooLarge(size, peerMax))
    return scopedMessageSends.piece(kind, payload, Boundary.End, policy.toDuration())
}

/**
 * Sends one message of [kind] built from pieces: [body] sends each with [PieceWriter.more] and the last with [PieceWriter.end]; a [body]
 * that returns having sent no last piece ends the message with an empty one. A [body] that throws abandons the message, which the
 * reader sees cut, and rethrows. A message that grows past [MessageOut.peerMax] is refused with [TooLarge] and abandoned.
 */
suspend fun <K> MessageOut<K>.sendPieces(
    kind: K,
    policy: Deadline = writePolicy,
    body: suspend PieceWriter<K>.() -> Unit,
): Outcome<Unit> {
    val writer = PieceWriter(kind, scopedMessageSends, peerMax, policy.toDuration())
    try {
        writer.body()
    } catch (thrown: Throwable) {
        scopedMessageSends.abandon()
        throw thrown
    }
    return writer.finish()
}

/** The pieces of one message being sent by [sendPieces]. Valid only inside its body. */
@ExperimentalIoApi
class PieceWriter<K> internal constructor(
    private val kind: K,
    private val sends: MessageSends<K>,
    private val limit: MessageLimit,
    private val deadline: Duration,
) {
    private enum class Phase { Open, Ended, Failed }

    private var phase = Phase.Open
    private var total = 0L
    private var failure: Failure = NOT_FAILED

    /** Sends [piece] as a piece of the message, with more to follow. The caller's buffer is borrowed, as for [send]. */
    suspend fun more(piece: ReadBuffer): Outcome<Unit> = send(piece, Boundary.More)

    /** Sends [piece] as the message's last piece. Nothing more can be sent. */
    suspend fun end(piece: ReadBuffer): Outcome<Unit> = send(piece, Boundary.End)

    internal suspend fun finish(): Outcome<Unit> =
        when (phase) {
            Phase.Open -> send(ReadBuffer.EMPTY_BUFFER, Boundary.End)
            Phase.Ended -> Outcome.Ok
            Phase.Failed -> Outcome.failed(failure)
        }

    private suspend fun send(
        piece: ReadBuffer,
        boundary: Boundary,
    ): Outcome<Unit> {
        when (phase) {
            Phase.Failed -> return Outcome.failed(failure)
            Phase.Ended -> throw MessageAlreadyEnded()
            Phase.Open -> Unit
        }
        total += piece.remaining()
        if (!limit.admits(total)) {
            sends.abandon()
            return fail(tooLarge(total, limit))
        }
        val answer = sends.piece(kind, piece, boundary, deadline)
        answer.fold({
            if (boundary == Boundary.End) phase = Phase.Ended
        }, { why ->
            failure = why
            phase = Phase.Failed
        })
        return answer
    }

    private fun fail(why: Failure): Outcome<Unit> {
        failure = why
        phase = Phase.Failed
        return Outcome.failed(why)
    }

    private companion object {
        val NOT_FAILED: Failure = TooLarge(0L, 0L)
    }
}

private fun tooLarge(
    size: Long,
    limit: MessageLimit,
): TooLarge =
    TooLarge(
        size,
        when (limit) {
            MessageLimit.Unbounded -> Long.MAX_VALUE
            is MessageLimit.Bytes -> limit.size.inWholeBytes
        },
    )

/** A piece was sent through a [PieceWriter] after the message's last one: the message is over, and a new one is a new send. */
class MessageAlreadyEnded internal constructor() : IllegalStateException("the message already ended with its last piece")

@file:OptIn(InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io.message

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.messageNotSent
import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.MessageNotSent
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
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
    suspend fun closeWrite(): Outcome<Unit, CloseWriteFailed>
}

/** What an engine takes to send a message, one piece at a time. */
@InternalIoApi
interface MessageSends<in K> {
    /** The channel's memory, from its own config: what a view of the channel as bytes builds its writes in ([asStream]). */
    val memory: BufferFactory

    /** What the bounds of its sends are counted on: the clock of the channel's own config. */
    @OptIn(ExperimentalSansIoApi::class)
    val clock: Clock

    /** Told by the engine when our sending direction is over, however it ends. */
    val over: SendsOver

    /**
     * Sends [bytes] (from position to limit, borrowed for the call: an engine that queues copies) as the next piece of the message of
     * [kind] (read on the first piece of a message), the last of it when [boundary] is [Boundary.End], without waiting: [Unit] when
     * taken, the [Failure] why not, or [NotNow] with nothing taken, after which [pieceWaiting] is called. Plain references, so a piece
     * taken at once allocates nothing.
     */
    fun pieceNow(
        kind: K,
        bytes: ReadBuffer,
        boundary: Boundary,
    ): Any = NotNow

    /** After [pieceNow] answered not-now: the same, waiting at most [deadline]. Answers [Unit] or the [Failure]; never [NotNow]. */
    suspend fun pieceWaiting(
        kind: K,
        bytes: ReadBuffer,
        boundary: Boundary,
        deadline: Duration,
    ): Any

    /** The message under way will never get its last piece (its sender threw): the reader must see it cut, never whole. Never suspends. */
    fun abandon()
}

/**
 * Sends [payload] as one whole message of [kind]. A message over [MessageOut.peerMax] is refused with [TooLarge] and nothing is sent. The
 * failure otherwise is the [com.ditchoom.outcome.End] the channel came to, or [com.ditchoom.outcome.DeadlinePassed].
 */
suspend inline fun <K> MessageOut<K>.send(
    kind: K,
    payload: ReadBuffer,
    policy: Deadline = writePolicy,
): Outcome<Unit, MessageNotSent> {
    val size = payload.remaining().toLong()
    if (!peerMax.admits(size)) return Outcome.failed(messageTooLarge(size, peerMax))
    val sends = scopedMessageSends
    var sent = sends.pieceNow(kind, payload, Boundary.End)
    if (sent === NotNow) sent = sends.pieceWaiting(kind, payload, Boundary.End, policy.toDuration())
    return if (sent is Failure) Outcome.failed(messageNotSent(sent)) else Outcome.Ok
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
): Outcome<Unit, MessageNotSent> {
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
    private var failure: MessageNotSent = NOT_FAILED

    /** Sends [piece] as a piece of the message, with more to follow. The caller's buffer is borrowed, as for [send]. */
    suspend fun more(piece: ReadBuffer): Outcome<Unit, MessageNotSent> = send(piece, Boundary.More)

    /** Sends [piece] as the message's last piece. Nothing more can be sent. */
    suspend fun end(piece: ReadBuffer): Outcome<Unit, MessageNotSent> = send(piece, Boundary.End)

    internal suspend fun finish(): Outcome<Unit, MessageNotSent> =
        when (phase) {
            Phase.Open -> send(ReadBuffer.EMPTY_BUFFER, Boundary.End)
            Phase.Ended -> Outcome.Ok
            Phase.Failed -> Outcome.failed(failure)
        }

    private suspend fun send(
        piece: ReadBuffer,
        boundary: Boundary,
    ): Outcome<Unit, MessageNotSent> {
        when (phase) {
            Phase.Failed -> return Outcome.failed(failure)
            Phase.Ended -> throw MessageAlreadyEnded()
            Phase.Open -> Unit
        }
        total += piece.remaining()
        if (!limit.admits(total)) {
            sends.abandon()
            return fail(messageTooLarge(total, limit))
        }
        var sent = sends.pieceNow(kind, piece, boundary)
        if (sent === NotNow) sent = sends.pieceWaiting(kind, piece, boundary, deadline)
        if (sent is Failure) return fail(messageNotSent(sent))
        if (boundary == Boundary.End) phase = Phase.Ended
        return Outcome.Ok
    }

    private fun fail(why: MessageNotSent): Outcome<Unit, MessageNotSent> {
        failure = why
        phase = Phase.Failed
        return Outcome.failed(why)
    }

    private companion object {
        val NOT_FAILED: MessageNotSent = TooLarge(0L, 0L)
    }
}

@PublishedApi
internal fun messageTooLarge(
    size: Long,
    limit: MessageLimit,
): TooLarge = TooLarge(size, limit.size.inWholeBytes)

/** A piece was sent through a [PieceWriter] after the message's last one: the message is over, and a new one is a new send. */
class MessageAlreadyEnded internal constructor() : IllegalStateException("the message already ended with its last piece")

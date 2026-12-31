@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io.message

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BidiStream
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ResettableSendStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.StreamCode
import com.ditchoom.io.ThrownFailures
import com.ditchoom.io.afterSending
import com.ditchoom.io.chunk.CallBound
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.transferFailed
import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import kotlin.time.Duration

/**
 * A reliable channel of messages, both directions: a WebSocket, a reliable ordered data channel. Every message sent arrives, once, whole
 * and in order, or the channel ends and the reader sees the message cut ([MessageEnd.Cut]).
 *
 * A protocol that needs reliable messages takes this type, and the compiler refuses a [LossyChannel] there: they share no type, because
 * a loss in a message channel's carrier is a hole the protocol above would read as a message.
 *
 * [K] is the carrier's message kind (WebSocket text or binary, the payload protocol identifier of a data channel), and [C] its
 * code space for ending the channel.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface MessageChannel<K, in C : StreamCode> :
    MessageIn<K>,
    MessageOut<K> {
    /**
     * Ends both directions at once with [code]: our unsent messages are dropped, the peer's reads end `End.PeerReset(code.end)` (a
     * message under way is cut by it) and our own sends fail `End.WeReset`. Never suspends. Idempotent: the first end of the channel wins.
     */
    fun reset(code: C)
}

/**
 * A channel of messages that may be lost: an unordered or partially reliable data channel. It is the datagram endpoint with a
 * [label] and no peer address (the peer is the channel's far end). A lost message is a hole, so it has no byte-stream view and no
 * `asStream`: bytes would show the hole as a shorter stream.
 *
 * Sends never wait and answer a [DatagramSend] at once, as every datagram endpoint does: [DatagramSend.Sent], or
 * [DatagramSend.Dropped] with a typed reason ([com.ditchoom.io.datagram.DatagramDrop.Full], `TooBig`, `Unreachable`, `Closed`). A drop is a fact
 * the caller reads, not a failure. Receives are [receive] and [receiveEach], each message lent to the block as a [ReceivedLossy]: it has no peer, because a data
 * channel has no socket address.
 *
 * Write ownership: the caller's buffer is borrowed for the call; its position is where it was before.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface LossyChannel {
    /** The channel's label, as the peer opened it with. */
    val label: String

    /** What the path may do to a message of this channel. */
    val delivery: DatagramDelivery

    /** The largest message one send can carry (the peer's advertised maximum). */
    val maxPayload: ByteCount

    /**
     * The member behind the [receive] and [receiveEach] extensions: suspends until a message arrived, runs [handler] once on it (lent for
     * the call) and answers [ReceiveStep.Delivered], or answers [com.ditchoom.io.datagram.DatagramReceipt.Closed] once the channel
     * ends. Allocates nothing per message. One receive at a time.
     */
    @InternalIoApi
    suspend fun receiveStep(handler: LossyHandler): ReceiveStep

    /** Sends [payload] as one message. Never waits. */
    fun send(payload: ReadBuffer): DatagramSend

    /** Closes the channel. Idempotent. Once closed, a receive answers `Closed` and a send answers `Dropped.Closed`. */
    fun close()
}

/**
 * A byte stream whose reset takes the code space [C]: what [asStream] answers. Its halves are the plain ones, and it also resets one stream
 * (the channel) with a code.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface ResettableBidiStream<in C : StreamCode> :
    BidiStream,
    ResettableSendStream<C>

/**
 * This channel as a stream of bytes, without a copy: what a read lends is the memory of the channel's own pieces, in order, with the
 * message boundaries dropped; what a write sends goes to the channel as messages of [kind] each at most [MessageOut.peerMax] long,
 * cut from the caller's buffer in place. [MessageOut.closeWrite] is the stream's `closeWrite`, and [MessageChannel.reset] its reset.
 *
 * Bytes to messages is never implicit the other way round: a byte stream becomes messages only through an explicit framer.
 * Use one of the two views of a channel at a time.
 */
@ExperimentalIoApi
fun <K, C : StreamCode> MessageChannel<K, C>.asStream(kind: K): ResettableBidiStream<C> = MessageChannelStream(this, kind)

private class MessageChannelStream<K, C : StreamCode>(
    private val channel: MessageChannel<K, C>,
    private val kind: K,
) : ResettableBidiStream<C> {
    override val readPolicy: Deadline get() = channel.readPolicy
    override val writePolicy: Deadline get() = channel.writePolicy

    private val view = channel.scopedMessages

    private val source =
        object : ChunkReads {
            override fun now(): Any = view.nextStreamBytesNow(Duration.INFINITE)

            override suspend fun next(deadline: Duration): Any = view.nextStreamBytes(deadline)

            // The buffers are the channel's: each goes back to its engine, and none leaves the channel (a retained one is copied).
            override fun giveBack(bytes: ReadBuffer) = view.release(bytes)

            override fun handOver(bytes: ReadBuffer) = null
        }

    @InternalIoApi
    override val scopedReads: ScopedReads = ChunkedReads(source, clock = channel.scopedMessageSends.clock)

    private val route =
        object : WriteRoute, ThrownFailures {
            private val sends = channel.scopedMessageSends
            override val clock: Clock get() = sends.clock

            /** Cuts [bytes] into messages at the peer's maximum, in place, as many as the channel takes without waiting. */
            override fun now(bytes: ReadBuffer): Any {
                while (bytes.hasRemaining()) {
                    val limit = bytes.limit()
                    bytes.setLimit(pieceEnd(bytes, limit))
                    val sent = sends.pieceNow(kind, bytes, Boundary.End)
                    bytes.setLimit(limit)
                    if (sent === NotNow) return NotNow // what was taken has moved the position; the write goes on from there
                    if (sent is Failure) return Refused(transferFailed(sent))
                }
                return Unit
            }

            override suspend fun write(
                bytes: ReadBuffer,
                deadline: Duration,
            ) = write(bytes, CallBound.of(deadline, clock), ahead = 0)

            /** The pieces of a write share one [bound]; [ahead] bytes of it went before these. */
            private suspend fun write(
                bytes: ReadBuffer,
                bound: CallBound,
                ahead: Long,
            ) {
                val from = bytes.position()
                while (bytes.hasRemaining()) {
                    val before = ahead + (bytes.position() - from)
                    val left = bound.left(clock)
                    if (!left.isPositive()) throw Refused(DeadlinePassed(before))
                    val limit = bytes.limit()
                    bytes.setLimit(pieceEnd(bytes, limit))
                    val sent = sends.pieceWaiting(kind, bytes, Boundary.End, left)
                    bytes.setLimit(limit)
                    if (sent is Failure) throw Refused(transferFailed(sent).afterSending(before))
                }
            }

            override suspend fun writeGroup(
                buffers: List<ReadBuffer>,
                deadline: Duration,
            ) {
                val bound = CallBound.of(deadline, clock)
                var ahead = 0L
                for (bytes in buffers) {
                    val size = bytes.remaining()
                    write(bytes, bound, ahead)
                    ahead += size
                }
            }

            override fun failure(thrown: Throwable): TransferFailed = if (thrown is Refused) thrown.failure else throw thrown

            private fun pieceEnd(
                bytes: ReadBuffer,
                limit: Int,
            ): Int = minOf(limit.toLong(), bytes.position() + channel.peerMax.size.inWholeBytes).toInt()
        }

    @InternalIoApi
    override val scopedSends: ScopedSends =
        // Closed by the channel's end, not by this view's own verbs alone: the channel can also end by itself, or by its peer.
        ChunkedSends(route, route, { channel.scopedMessageSends.memory }).also { channel.scopedMessageSends.over.whenOver(it::close) }

    // As every byte stream's closeWrite: what is queued leaves before our direction ends.
    @OptIn(InternalIoApi::class)
    override suspend fun closeWrite(): Outcome<Unit, CloseWriteFailed> {
        val owed = scopedSends.flushed(Deadline.UntilClosed)
        if (owed is Failure) return Outcome.failed(transferFailed(owed))
        return channel.closeWrite()
    }

    override fun reset(code: C) = channel.reset(code)
}

/** The channel answered [failure] for a piece of a stream write: carried from the route's write to its failure. */
private class Refused(
    val failure: TransferFailed,
) : Exception()

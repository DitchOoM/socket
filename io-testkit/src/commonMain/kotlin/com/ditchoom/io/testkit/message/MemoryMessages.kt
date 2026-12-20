@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.testkit.message

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceiveResult
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.LossyChannel
import com.ditchoom.io.message.MessageChannel
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.io.message.MessagePiece
import com.ditchoom.io.message.MessagePieces
import com.ditchoom.io.message.MessageSends
import com.ditchoom.io.message.ReceivedMessage
import com.ditchoom.io.testkit.MemoryStreamCode
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** The kinds of message of the in-memory channels: what a WebSocket calls text and binary. */
sealed interface MemoryKind {
    data object Text : MemoryKind

    data object Binary : MemoryKind
}

internal sealed interface Over {
    data object Open : Over

    class Ended(
        val end: End,
    ) : Over
}

/** One direction of an in-memory message channel: the pieces the writer sent, in order, and how the direction ended. */
internal class MessagePipe {
    sealed interface Step {
        class Piece(
            val kind: MemoryKind,
            val bytes: ReadBuffer,
            val boundary: Boundary,
        ) : Step

        class Ends(
            val how: End,
        ) : Step
    }

    val steps = Channel<Step>(Channel.UNLIMITED)

    /** Why the writer's sends fail now, once it did end. */
    var writerEnd: Over = Over.Open

    /** The end the reader's reads come to the moment they run, pieces unread or not: a reset. */
    var cutRead: Over = Over.Open

    /** The end the reader came to; every later read answers it again. */
    var readEnd: Over = Over.Open
}

/**
 * One end of an in-memory channel of reliable messages: what [memoryMessagePair] makes. Pieces are copied once, at the wire (the sender's
 * buffer is borrowed), and what the reader is lent is that copy: no later copy. [lastDelivered] and [lastBorrowed] are the two buffers a
 * zero-copy test compares.
 */
class MemoryMessageChannel internal constructor(
    private val outgoing: MessagePipe,
    private val incoming: MessagePipe,
    override val maxMessage: MessageLimit,
    override val peerMax: MessageLimit,
) : MessageChannel<MemoryKind, MemoryStreamCode> {
    override val readPolicy: Deadline = Deadline.UntilClosed
    override val writePolicy: Deadline = Deadline.UntilClosed

    /** The buffer of the piece the channel last lent a reader. */
    var lastDelivered: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        private set

    /** The caller's buffer of the piece the channel last took to send. */
    var lastBorrowed: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        private set

    private val holder = MessagePiece<MemoryKind>(MemoryKind.Binary)

    private val pieces =
        object : MessagePieces<MemoryKind> {
            override suspend fun next(deadline: Duration): Any {
                val over = incoming.readEnd
                if (over is Over.Ended) return over.end
                val cutBefore = incoming.cutRead
                if (cutBefore is Over.Ended) return cutBefore.end.also { incoming.readEnd = cutBefore }
                val step = withTimeoutOrNull(deadline) { incoming.steps.receive() } ?: return DeadlinePassed(0)
                val cutWhileWaiting = incoming.cutRead
                if (cutWhileWaiting is Over.Ended) return cutWhileWaiting.end.also { incoming.readEnd = cutWhileWaiting }
                return when (step) {
                    is MessagePipe.Step.Piece -> {
                        lastDelivered = step.bytes
                        holder.set(step.kind, step.bytes, step.boundary)
                    }
                    is MessagePipe.Step.Ends -> step.how.also { incoming.readEnd = Over.Ended(it) }
                }
            }
        }

    @InternalIoApi
    override val scopedMessages: ReceivedMessage<MemoryKind> = ReceivedMessage(pieces, maxMessage)

    private val sends =
        object : MessageSends<MemoryKind> {
            override suspend fun pieceWaiting(
                kind: MemoryKind,
                bytes: ReadBuffer,
                boundary: Boundary,
                deadline: Duration,
            ): Any = pieceNow(kind, bytes, boundary)

            // The queue is unbounded: a send never waits.
            override fun pieceNow(
                kind: MemoryKind,
                bytes: ReadBuffer,
                boundary: Boundary,
            ): Any =
                when (val ended = outgoing.writerEnd) {
                    is Over.Ended -> ended.end
                    Over.Open -> {
                        lastBorrowed = bytes
                        val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
                        copy.write(bytes)
                        copy.resetForRead()
                        outgoing.steps.trySend(MessagePipe.Step.Piece(kind, copy, boundary))
                        Unit
                    }
                }

            override fun abandon() = reset(MemoryStreamCode(0L), EndCode.None)
        }

    @InternalIoApi
    override val scopedMessageSends: MessageSends<MemoryKind> = sends

    override suspend fun closeWrite(): Outcome<Unit> {
        when (val ended = outgoing.writerEnd) {
            is Over.Ended -> return if (ended.end === End.WeFinished) Outcome.Ok else Outcome.failed(ended.end)
            Over.Open -> {
                outgoing.writerEnd = Over.Ended(End.WeFinished)
                outgoing.steps.trySend(MessagePipe.Step.Ends(End.PeerFinished))
                return Outcome.Ok
            }
        }
    }

    override fun reset(code: MemoryStreamCode) = reset(code, code.end)

    private fun reset(
        code: MemoryStreamCode,
        end: EndCode,
    ) {
        if (outgoing.writerEnd !is Over.Open && incoming.cutRead !is Over.Open) return
        val seen = End.PeerReset(end)
        if (outgoing.writerEnd is Over.Open) {
            outgoing.writerEnd = Over.Ended(End.WeReset(end))
            outgoing.cutRead = Over.Ended(seen)
            outgoing.steps.trySend(MessagePipe.Step.Ends(seen))
        }
        if (incoming.cutRead is Over.Open) {
            val ours = End.WeReset(end)
            incoming.cutRead = Over.Ended(ours)
            incoming.steps.trySend(MessagePipe.Step.Ends(ours))
            if (incoming.writerEnd is Over.Open) incoming.writerEnd = Over.Ended(seen)
        }
    }

    /** The peer's side ignoring the limit it advertised: [bytes] arrive as one whole message, unchecked by [peerMax]. */
    fun sendPastTheLimit(bytes: ReadBuffer) {
        val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
        copy.write(bytes)
        copy.resetForRead()
        outgoing.steps.trySend(MessagePipe.Step.Piece(MemoryKind.Binary, copy, Boundary.End))
    }
}

/**
 * Two ends of one in-memory channel of reliable messages. What the left end receives is limited to [leftReceives] (and so is what the
 * right end may send, as its [MessageChannel.peerMax]), and the same for the right end and [rightReceives].
 */
fun memoryMessagePair(
    leftReceives: MessageLimit = MessageLimit.Default,
    rightReceives: MessageLimit = MessageLimit.Default,
): Pair<MemoryMessageChannel, MemoryMessageChannel> {
    val toRight = MessagePipe()
    val toLeft = MessagePipe()
    return MemoryMessageChannel(toRight, toLeft, leftReceives, rightReceives) to
        MemoryMessageChannel(toLeft, toRight, rightReceives, leftReceives)
}

/**
 * One end of an in-memory lossy channel: a bounded queue of [capacity] messages per direction. A send that finds the queue full is
 * dropped ([DatagramSend.Dropped.Full]) and one over [maxPayload] is `TooBig`; [sever] makes the path gone (`PathGone`).
 */
class MemoryLossyChannel internal constructor(
    override val label: String,
    override val maxPayload: ByteCount,
    private val outgoing: Channel<ReadBuffer>,
    private val incoming: Channel<ReadBuffer>,
    private val path: Path,
) : LossyChannel {
    internal class Path {
        var severed: Over = Over.Open
    }

    private var state: Over = Over.Open

    private val lender = DatagramLender()

    override val delivery: DatagramDelivery = DatagramDelivery.Raw

    override fun send(payload: ReadBuffer): DatagramSend {
        if (state is Over.Ended) return DatagramSend.Dropped.Closed
        if (path.severed is Over.Ended) return DatagramSend.Dropped.PathGone
        val size = payload.remaining()
        if (size.bytes.inWholeBytes > maxPayload.inWholeBytes) return DatagramSend.Dropped.TooBig
        val copy = BufferFactory.managed().allocate(size.bytes)
        val at = payload.position()
        copy.write(payload)
        copy.resetForRead()
        payload.position(at)
        return if (outgoing.trySend(copy).isSuccess) DatagramSend.Sent else DatagramSend.Dropped.Full
    }

    override fun close() {
        if (state is Over.Ended) return
        state = Over.Ended(End.WeFinished)
        outgoing.close()
        incoming.cancel()
    }

    /** The path to the peer is gone: later sends are dropped as `PathGone`. */
    fun sever() {
        path.severed = Over.Ended(End.PeerFinished)
    }

    @InternalIoApi
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        val got = incoming.receiveCatching()
        val bytes = got.getOrNull() ?: return DatagramReceiveResult.Closed()
        return lender.lend(bytes, UNSET_PEER, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
    }

    private companion object {
        val UNSET_PEER = SocketAddress(IpAddress.V4(0), Port(1))
    }
}

/** Two ends of one in-memory lossy channel with [label], each holding at most [capacity] unread messages. */
fun memoryLossyPair(
    label: String = "lossy",
    capacity: Int = 8,
    maxPayload: ByteCount = 1200.bytes,
): Pair<MemoryLossyChannel, MemoryLossyChannel> {
    val toRight = Channel<ReadBuffer>(capacity)
    val toLeft = Channel<ReadBuffer>(capacity)
    val path = MemoryLossyChannel.Path()
    return MemoryLossyChannel(label, maxPayload, toRight, toLeft, path) to MemoryLossyChannel(label, maxPayload, toLeft, toRight, path)
}

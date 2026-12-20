@file:OptIn(InternalIoApi::class, ExperimentalContracts::class)

package com.ditchoom.io.message

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.LentDsl
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration

/**
 * The receiving half of a reliable channel of messages: every message arrives, once, whole and in order, as pieces of bytes up to its end. A
 * WebSocket and a reliable ordered data channel are one. Read it with [receive] and [receiveEach], and a message's bytes with [readEach]
 * and [readAll].
 *
 * A channel has one reader at a time. The message a block is given is valid only while the block runs ([ReceivedMessage]).
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface MessageIn<out K> {
    /** How long a read waits for a message, or for the next piece of one, when the call names no other policy. */
    val readPolicy: Deadline

    /** The largest message this side accepts: advertised to the peer and enforced on what it sends. One value for both. */
    val maxMessage: MessageLimit

    /** What the read verbs are inlined over. */
    @InternalIoApi
    val scopedMessages: ReceivedMessage<K>
}

/**
 * What an engine's receive memory hands the library, one piece at a time. The piece is the engine's own: it stays valid until
 * the next [next] or [giveBack], and the library lends it to the reader's block and no further.
 */
@InternalIoApi
interface MessagePieces<K> {
    /**
     * The next piece, waiting at most [deadline]: the engine's one [MessagePiece] set to it, or the [Failure] the channel's
     * reads came to ([End] for good; a [com.ditchoom.outcome.DeadlinePassed] leaves the channel readable). A plain reference, not
     * a sealed result, so a piece that is there allocates nothing.
     */
    suspend fun next(deadline: Duration): Any

    /** A buffer [next] answered is done with. The default does nothing: pieces are the engine's. */
    fun giveBack(bytes: ReadBuffer) = Unit
}

/** The one piece an engine answers [MessagePieces.next] with, reused: nothing is allocated per piece. */
@InternalIoApi
class MessagePiece<K>
    @InternalIoApi
    constructor(
        kind: K,
    ) {
        /** The message's kind, set on every piece of the message. */
        var kind: K = kind
            private set

        /** The piece's bytes, from position to limit. */
        var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
            private set

        /** Whether this piece ends its message. */
        var boundary: Boundary = Boundary.End
            private set

        /** Sets the piece the next [MessagePieces.next] answers. */
        fun set(
            kind: K,
            bytes: ReadBuffer,
            boundary: Boundary,
        ): MessagePiece<K> {
            this.kind = kind
            this.bytes = bytes
            this.boundary = boundary
            return this
        }
    }

/**
 * One received message, lent to the block of [receive] and [receiveEach]: valid only while the block runs. [kind] and every piece
 * lent by [readEach] throw [LentAfterScope] after it. [readAll] (garbage-collected memory, nothing to close) or a [Lent.retain]
 * inside [readEach] is the only way to keep bytes.
 *
 * One instance per channel serves every message it receives, so a message and its pieces allocate nothing. A reference kept past
 * the block is refused until the channel lends its next message, and then names that one: do not keep it. What the block leaves
 * unread of the message is skipped, so the next [receive] starts at the next message.
 */
@LentDsl
@ExperimentalIoApi
class ReceivedMessage<out K>
    @InternalIoApi
    constructor(
        private val pieces: MessagePieces<@UnsafeVariance K>,
        private val limit: MessageLimit,
    ) {
        private enum class Phase { Between, InMessage }

        private val stripe = Leases.stripe()
        private var messageLease = NOT_LENT
        private var pieceLease = NOT_LENT
        private var phase = Phase.Between

        // Each of these holds a reference or its sentinel; none is null.
        private var head: Any = NoPiece
        private var current: Any = NoPiece
        private var anchor: Any = NoPiece
        private var over: Any = NotOver
        private var total = 0L
        private var wait: Duration = Duration.INFINITE

        /** What the engine tagged this message with: a WebSocket text or binary, an SCTP payload protocol. */
        @Suppress("UNCHECKED_CAST")
        val kind: K get() = lentMessage { (anchor as MessagePiece<K>).kind }

        /**
         * Takes the message after the one before it (skipping what that one left unread), waiting as [policy] allows: this, with the
         * message lent; or the [Failure] why not. A [End] answers the same for good.
         */
        @InternalIoApi
        suspend fun begin(policy: Deadline): Any {
            val started = start(policy.toDuration())
            if (started is Failure) return started
            messageLease = Leases.lend(ReadBuffer.EMPTY_BUFFER, stripe)
            return this
        }

        /** [begin] without lending the message: for a byte-stream view of the channel, which reads across messages. */
        private suspend fun start(waitFor: Duration): Any {
            if (over !== NotOver) return over
            wait = waitFor
            if (phase == Phase.InMessage) skipRest()
            if (over !== NotOver) return over
            val first = pieces.next(wait)
            if (first is Failure) return noteFailure(first)
            head = first
            anchor = first
            total = 0L
            phase = Phase.InMessage
            return this
        }

        /**
         * The next bytes of the channel read as a stream, messages end to end: the engine's own buffer of the next non-empty piece, which
         * [release] gives back; or the [Failure] the channel came to, an [End] cutting a message under way included. Waits at most [waitFor].
         */
        @InternalIoApi
        suspend fun nextStreamBytes(waitFor: Duration): Any {
            while (true) {
                if (phase == Phase.Between) {
                    val started = start(waitFor)
                    if (started is Failure) return started
                }
                wait = waitFor
                val step = takePiece()
                if (step is MessageEnd.Cut) return step.end
                if (step is Failure) return step
                val bytes = (step as MessagePiece<*>).bytes
                if (bytes.hasRemaining()) return bytes
                pieces.giveBack(bytes)
            }
        }

        /** The block is done: the message is no longer lent. What it left unread is skipped by the next [begin]. */
        @InternalIoApi
        fun done() {
            pieceDone()
            if (messageLease != NOT_LENT) {
                val lease = messageLease
                messageLease = NOT_LENT
                Leases.end(lease)
            }
        }

        /**
         * The next piece of the message: its [Boundary], with the bytes at [pieceBytes]; or [MessageEnd.Cut] when the channel ended
         * (or the message passed the limit) before the message got its last piece. The piece stays the engine's until [pieceDone].
         */
        @InternalIoApi
        suspend fun nextPiece(): Any {
            pieceDone()
            val step = takePiece()
            if (step is MessageEnd) return step
            if (step is Failure) return MessageEnd.Cut(LinkFailures.idle)
            current = step
            return (step as MessagePiece<*>).boundary
        }

        /** The next piece taken from the engine and counted against the limit: the [MessagePiece], the [MessageEnd.Cut] that ended the message, or the [Failure] of a wait that passed. */
        private suspend fun takePiece(): Any {
            val got: Any =
                if (head !== NoPiece) {
                    head.also { head = NoPiece }
                } else {
                    pieces.next(wait)
                }
            if (got is Failure) return cutBy(got)
            @Suppress("UNCHECKED_CAST")
            val piece = got as MessagePiece<K>
            total += piece.bytes.remaining()
            if (!limit.admits(total)) {
                pieces.giveBack(piece.bytes)
                val overrun = End.Overrun(Limit.MessageBytes, (limit as MessageLimit.Bytes).size.inWholeBytes)
                over = overrun
                phase = Phase.Between
                return MessageEnd.Cut(overrun)
            }
            if (piece.boundary == Boundary.End) phase = Phase.Between
            return piece
        }

        /** The bytes of the piece [nextPiece] answered, as the engine holds them: for the library's own streams, unguarded. */
        @InternalIoApi
        fun pieceBytes(): ReadBuffer = (current as MessagePiece<*>).bytes

        /** Lends the piece [nextPiece] answered to a block: its bytes valid until [pieceDone]. */
        @InternalIoApi
        fun lendPiece(): Lent {
            pieceLease = Leases.lend(pieceBytes(), stripe)
            return Lent(pieceLease)
        }

        /** The piece is done: the lease ends and the engine takes its buffer back. Safe to call with none lent. */
        @InternalIoApi
        fun pieceDone() {
            if (current === NoPiece) return
            val bytes = pieceBytes()
            current = NoPiece
            if (pieceLease != NOT_LENT) {
                val lease = pieceLease
                pieceLease = NOT_LENT
                Leases.end(lease)
            }
            pieces.giveBack(bytes)
        }

        /** Whether a message is under way: a piece was taken and its last one was not (the stream view reads across messages). */
        @InternalIoApi
        fun inMessage(): Boolean = phase == Phase.InMessage

        /** Hands a piece the engine gave back to the engine's buffer pool: for a stream view whose chunk is done. */
        @InternalIoApi
        fun release(bytes: ReadBuffer) = pieces.giveBack(bytes)

        private suspend fun skipRest() {
            while (phase == Phase.InMessage) {
                val skipped = if (head !== NoPiece) head.also { head = NoPiece } else pieces.next(wait)
                if (skipped is Failure) {
                    noteFailure(skipped)
                    phase = Phase.Between
                    return
                }
                @Suppress("UNCHECKED_CAST")
                val piece = skipped as MessagePiece<K>
                pieces.giveBack(piece.bytes)
                if (piece.boundary == Boundary.End) phase = Phase.Between
            }
        }

        /** The channel's end stays; a wait that passed leaves it readable. */
        private fun noteFailure(failure: Failure): Failure {
            if (failure is End) over = failure
            return failure
        }

        /** An [End] cuts the message under way; a wait that passed is answered as it is, leaving the message and the channel as they were. */
        private fun cutBy(failure: Failure): Any {
            noteFailure(failure)
            if (failure !is End) return failure
            phase = Phase.Between
            return MessageEnd.Cut(failure)
        }

        private inline fun <T> lentMessage(read: () -> T): T {
            // 0 is no lease at all, and a slot of the table that was never lent holds 0 as well: ask here.
            if (messageLease == NOT_LENT) throw LentAfterScope()
            Leases.check(messageLease)
            return read()
        }

        private object NoPiece

        private object NotOver

        private companion object {
            const val NOT_LENT = 0L
        }
    }

/**
 * Waits for the channel's next message, lends it to [block] and answers what it made. The message is valid only inside [block]:
 * read its pieces with [readEach] or keep it with [readAll]. [policy] bounds each wait, never [block].
 *
 * ```
 * val text = channel.receive { readAll().orReturn { why -> return why } }
 * ```
 *
 * The failure is the [End] the channel came to, or [com.ditchoom.outcome.DeadlinePassed], after which the channel can be read
 * again. What [block] left unread of the message is skipped.
 */
suspend inline fun <K, R> MessageIn<K>.receive(
    policy: Deadline = readPolicy,
    block: ReceivedMessage<K>.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val message = scopedMessages
    val began = message.begin(policy)
    if (began is Failure) return Outcome.failed(began)
    try {
        return Outcome.ok(message.block())
    } finally {
        message.done()
    }
}

/**
 * [receive] again and again until the channel ends, and answers how it did. A bounded [policy] that passes ends the loop as
 * [End.Lost] with [com.ditchoom.outcome.LossKind.IdleTimeout]; the channel is still open then.
 */
suspend inline fun <K> MessageIn<K>.receiveEach(
    policy: Deadline = Deadline.UntilClosed,
    each: ReceivedMessage<K>.() -> Unit,
): End {
    while (true) receive(policy, each).fold({ }, { return it.asMessageLoopEnd() })
}

@PublishedApi
internal fun Failure.asMessageLoopEnd(): End = if (this is End) this else LinkFailures.idle

/**
 * Reads the message piece by piece, each lent in place to [each] with its [Boundary]: no copy, valid only while [each] runs. The
 * answer is [MessageEnd.Whole] once the piece with [Boundary.End] was read, or [MessageEnd.Cut] when the channel ended first. It
 * is never half a message with nothing to say so.
 *
 * ```
 * val end = message.readEach { boundary -> out.write(this) }
 * ```
 */
suspend inline fun <K> ReceivedMessage<K>.readEach(each: Lent.(Boundary) -> Unit): MessageEnd {
    while (true) {
        val step = nextPiece()
        if (step is MessageEnd) return step
        val boundary = step as Boundary
        val lent = lendPiece()
        try {
            lent.each(boundary)
        } finally {
            pieceDone()
        }
        if (boundary == Boundary.End) return MessageEnd.Whole
    }
}

/**
 * Reads the whole message into one buffer of the caller's own, ready to read, in memory from [factory] (garbage collected, nothing to close):
 * the way to keep a message past its block. It copies each piece, so reach for [readEach] when the bytes are used in place. A message
 * cut off answers the end that cut it; one over the channel's limit answers [End.Overrun].
 */
suspend fun <K> ReceivedMessage<K>.readAll(factory: BufferFactory = BufferFactory.Default): Outcome<PlatformBuffer> {
    val pieces = ArrayList<PlatformBuffer>(1)
    var size = 0
    val end =
        readEach { _ ->
            val own = copy(factory)
            size += own.remaining()
            pieces += own
        }
    return when (end) {
        is MessageEnd.Cut -> Outcome.failed(end.end)
        MessageEnd.Whole ->
            if (pieces.size == 1) {
                Outcome.ok(pieces[0])
            } else {
                val whole = factory.allocate(size.bytes)
                for (piece in pieces) whole.write(piece)
                whole.resetForRead()
                Outcome.ok(whole)
            }
    }
}

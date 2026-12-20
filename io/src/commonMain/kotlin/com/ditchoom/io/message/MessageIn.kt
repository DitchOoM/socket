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
import com.ditchoom.io.chunk.NotNow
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
 * the next [now], [next] or [giveBack], and the library lends it to the reader's block and no further.
 */
@InternalIoApi
interface MessagePieces<K> {
    /**
     * The next piece without waiting: the engine's one [MessagePiece] set to it, the [Failure] the channel's reads came to ([End] for
     * good), or [NotNow], after which [next] is called. A plain reference, not a sealed result, so a piece that is there allocates
     * nothing, and a read that finds one makes no call that suspends.
     */
    fun now(): Any = NotNow

    /**
     * The next piece, waiting at most [deadline]: as [now] answers, never [NotNow]. A [com.ditchoom.outcome.DeadlinePassed] leaves the
     * channel readable.
     */
    suspend fun next(deadline: Duration): Any

    /** A buffer [now] or [next] answered is done with. The default does nothing: pieces are the engine's. */
    fun giveBack(bytes: ReadBuffer) = Unit

    /**
     * The peer ignored the channel's [MessageLimit] and the library cut its message: [reason] is the [End.Overrun]. The engine must end the
     * channel, for the peer too (a reset it can send, or the closest its carrier has), and must not take a piece after it. No default:
     * an engine cannot compile without deciding what ending the channel means for its carrier. Called once, on the reader's thread,
     * and the channel's own reads already answer [reason].
     */
    fun stop(reason: End.Overrun)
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
 *
 * Each read verb starts with a call that does not suspend and, only when that answers [isNotNow], makes one that does: a piece that is
 * there allocates nothing.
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

        /** Whether [taken], which a verb here answered, says the call must be made again in its waiting form. */
        @InternalIoApi
        fun isNotNow(taken: Any): Boolean = taken === NotNow

        /**
         * Takes the message after the one before it (skipping what that one left unread) without waiting: this, with the message lent; the
         * [Failure] why not (an [End] answers the same for good); or [isNotNow], after which [beginWaiting] is called. [policy] bounds the waits.
         */
        @InternalIoApi
        fun beginNow(policy: Deadline): Any {
            wait = policy.toDuration()
            val started = startNow()
            return if (started === this) lendMessage() else started
        }

        /** After [beginNow] answered not-now: the same, waiting as the policy of [beginNow] allows. Never not-now. */
        @InternalIoApi
        suspend fun beginWaiting(): Any {
            val started = start()
            return if (started === this) lendMessage() else started
        }

        private fun lendMessage(): Any {
            messageLease = Leases.lend(ReadBuffer.EMPTY_BUFFER, stripe)
            return this
        }

        /** The block is done: the message is no longer lent. What it left unread is skipped by the next begin. */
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
         * The next piece of the message without waiting: its [Boundary], with the bytes at [pieceBytes]; [MessageEnd.Cut] when the channel ended
         * (or the message passed the limit) before the message got its last piece; or [isNotNow], after which [nextPieceWaiting] is called. The
         * piece stays the engine's until [pieceDone].
         */
        @InternalIoApi
        fun nextPieceNow(): Any {
            pieceDone()
            val got = if (head !== NoPiece) head.also { head = NoPiece } else pieces.now()
            return if (got === NotNow) NotNow else pieceAnswer(accept(got))
        }

        /** After [nextPieceNow] answered not-now: the same, waiting. Never not-now. */
        @InternalIoApi
        suspend fun nextPieceWaiting(): Any {
            val got = if (head !== NoPiece) head.also { head = NoPiece } else pieces.next(wait)
            return pieceAnswer(accept(got))
        }

        private fun pieceAnswer(step: Any): Any {
            if (step is MessageEnd) return step
            if (step is Failure) return MessageEnd.Cut(LinkFailures.idle)
            current = step
            return (step as MessagePiece<*>).boundary
        }

        /**
         * The next bytes of the channel read as a stream, messages end to end, without waiting: the engine's own buffer of the next non-empty
         * piece, which [release] gives back; the [Failure] the channel came to (an [End] cutting a message under way included); or
         * [isNotNow], after which [nextStreamBytes] is called.
         */
        @InternalIoApi
        fun nextStreamBytesNow(waitFor: Duration): Any {
            wait = waitFor
            while (true) {
                if (phase == Phase.Between) {
                    val started = startNow()
                    if (started !== this) return started
                }
                val got = if (head !== NoPiece) head.also { head = NoPiece } else pieces.now()
                if (got === NotNow) return NotNow
                val bytes = streamBytes(accept(got))
                if (bytes !== NoPiece) return bytes
            }
        }

        /** After [nextStreamBytesNow] answered not-now: the same, waiting at most [waitFor]. Never not-now. */
        @InternalIoApi
        suspend fun nextStreamBytes(waitFor: Duration): Any {
            wait = waitFor
            while (true) {
                if (phase == Phase.Between) {
                    val started = start()
                    if (started !== this) return started
                }
                val got = if (head !== NoPiece) head.also { head = NoPiece } else pieces.next(wait)
                val bytes = streamBytes(accept(got))
                if (bytes !== NoPiece) return bytes
            }
        }

        /** The bytes a stream read takes of what [accept] answered, [NoPiece] for an empty piece (skipped), or the end that cut the message. */
        private fun streamBytes(step: Any): Any {
            if (step is MessageEnd.Cut) return step.end
            if (step is Failure) return step
            val bytes = (step as MessagePiece<*>).bytes
            if (bytes.hasRemaining()) return bytes
            pieces.giveBack(bytes)
            return NoPiece
        }

        /** The bytes of the piece [nextPieceNow] answered, as the engine holds them: for the library's own streams, unguarded. */
        @InternalIoApi
        fun pieceBytes(): ReadBuffer = (current as MessagePiece<*>).bytes

        /** Lends the piece [nextPieceNow] answered to a block: its bytes valid until [pieceDone]. */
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

        /** Hands a buffer the engine gave the stream view back to the engine: for a stream view whose chunk is done. */
        @InternalIoApi
        fun release(bytes: ReadBuffer) = pieces.giveBack(bytes)

        /** The first piece of the next message without waiting: this once it is held (the message is then under way), the [Failure], or not-now. */
        private fun startNow(): Any {
            if (over !== NotOver) return over
            while (phase == Phase.InMessage) {
                val skipped = if (head !== NoPiece) head.also { head = NoPiece } else pieces.now()
                if (skipped === NotNow) return NotNow
                val stopped = skip(skipped)
                if (stopped is Failure) return stopped
            }
            if (over !== NotOver) return over
            val first = pieces.now()
            return if (first === NotNow) NotNow else open(first)
        }

        private suspend fun start(): Any {
            if (over !== NotOver) return over
            while (phase == Phase.InMessage) {
                val skipped = if (head !== NoPiece) head.also { head = NoPiece } else pieces.next(wait)
                val stopped = skip(skipped)
                if (stopped is Failure) return stopped
            }
            if (over !== NotOver) return over
            return open(pieces.next(wait))
        }

        /** Drops a piece of the message being skipped: [Unit], or the [Failure] that stops the skipping (an [End] is the channel's for good). */
        private fun skip(skipped: Any): Any {
            if (skipped is Failure) {
                noteFailure(skipped)
                if (skipped is End) phase = Phase.Between
                return skipped
            }
            @Suppress("UNCHECKED_CAST")
            val piece = skipped as MessagePiece<K>
            pieces.giveBack(piece.bytes)
            if (piece.boundary == Boundary.End) phase = Phase.Between
            return Unit
        }

        private fun open(first: Any): Any {
            if (first is Failure) return noteFailure(first)
            head = first
            anchor = first
            total = 0L
            phase = Phase.InMessage
            return this
        }

        /** What one piece the engine gave comes to: the [MessagePiece] itself, the [MessageEnd.Cut] that ended the message, or the [Failure] of a wait that passed. */
        private fun accept(got: Any): Any {
            if (got is Failure) return cutBy(got)
            @Suppress("UNCHECKED_CAST")
            val piece = got as MessagePiece<K>
            total += piece.bytes.remaining()
            if (!limit.admits(total)) {
                pieces.giveBack(piece.bytes)
                val overrun = End.Overrun(Limit.MessageBytes, (limit as MessageLimit.Bytes).size.inWholeBytes)
                over = overrun
                phase = Phase.Between
                pieces.stop(overrun)
                return MessageEnd.Cut(overrun)
            }
            if (piece.boundary == Boundary.End) phase = Phase.Between
            return piece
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
    var began = message.beginNow(policy)
    if (message.isNotNow(began)) began = message.beginWaiting()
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
        var step = nextPieceNow()
        if (isNotNow(step)) step = nextPieceWaiting()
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

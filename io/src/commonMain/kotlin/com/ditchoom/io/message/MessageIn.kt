@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalContracts::class)
@file:MustUseReturnValues

package com.ditchoom.io.message

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.LentDsl
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.UnnamedFailures
import com.ditchoom.io.asLoopEnd
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.transferFailed
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.MessageNotRead
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PartAlreadyRead
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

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
    /** How long a [receive] waits, in all, for a message and the pieces of it that its block reads, when the call names no other policy. */
    val readPolicy: Deadline

    /**
     * The largest message this side accepts: advertised to the peer and enforced on what it sends. One value for both. It holds for every
     * message, also for one that is not read to its end: what is skipped of a message counts as what is read does, and a message that passes it
     * ends the channel with [End.Overrun].
     */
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

    /**
     * Who reads this channel: the engine must call [ChannelReader.leave] when nobody reads the channel's messages on (it was closed, reset or
     * given up on this side, or its owner went), or the part of a message that a read left behind stays in the channel's memory. No default: an
     * engine cannot compile without deciding when that is. Called once, as the channel's [ReceivedMessage] is made, so before any piece is asked for.
     */
    fun readBy(reader: ChannelReader)
}

/** The library's side of a channel, as its engine sees it ([MessagePieces.readBy]). */
@InternalIoApi
interface ChannelReader {
    /** Nobody reads this channel's messages on: what is held of one goes back to the channel's memory. Any thread, any number of times. */
    fun leave()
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
        @IgnorableReturnValue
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
 * A read whose wait ends (the deadline of the [receive], or a cancel) loses nothing: see [receive]. An engine whose channel is over for its
 * reader too says so ([MessagePieces.readBy]): what a read that never went on held of a message goes back to [memory] then.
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
        /** The channel's injected memory: where a part of a message waits for the rest of it. */
        memory: BufferFactory,
        /** The channel's clock: what a bounded wait is counted on. */
        private val clock: Clock,
    ) {
        private enum class Phase { Between, InMessage }

        /** What the next begin does with a message under way: lends it again, from where the read of it ended, or drops the rest of it. */
        private enum class Rest { GoesOn, Skipped }

        /** Whether a block was lent a piece of the message under way: what it saw nobody else sees again, so nobody is told the rest is the whole. */
        private enum class Seen { Nothing, Pieces }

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

        private var rest = Rest.Skipped
        private var seen = Seen.Nothing

        /** What came of a message that is read whole, before its last piece did. */
        private val held = HeldPart(memory).also { pieces.readBy(it) }

        /** The piece [held] bytes are lent again as. */
        private val again = MessagePiece<Any?>(NoPiece)

        /** What is left of the call's one wait: only time waited is taken off, never a block's. [mark] is when the part not yet taken off began. */
        private var wait: Duration = Duration.INFINITE
        private var mark = 0L

        /**
         * Pieces in a row that brought nothing the call is for: a run of them is time waited, though the engine never made the call wait. A call
         * with no deadline looks after every [IDLE_LOOK] of them whether its caller is still there.
         */
        private var idle = 0

        /** What the engine tagged this message with: a WebSocket text or binary, an SCTP payload protocol. */
        @Suppress("UNCHECKED_CAST")
        val kind: K get() = lentMessage { (anchor as MessagePiece<K>).kind }

        /** Whether [taken], which a verb here answered, says the call must be made again in its waiting form. */
        @InternalIoApi
        fun isNotNow(taken: Any): Boolean = taken === NotNow

        /**
         * Takes the message after the one before it (skipping what that one left unread; one whose read the deadline or a cancel ended goes on)
         * without waiting: this, with the message lent; the [Failure] why not (an [End] answers the same for good); or [isNotNow], after which
         * [beginWaiting] is called. [policy] bounds the waits up to [done], all of them together.
         */
        @InternalIoApi
        fun beginNow(policy: Deadline): Any {
            wait = policy.toDuration()
            idle = 0
            val started = startNow()
            return if (started === this) lendMessage() else started
        }

        /** After [beginNow] answered not-now: the same, waiting as the policy of [beginNow] allows. Never not-now. */
        @InternalIoApi
        suspend fun beginWaiting(): Any {
            // [start] is inlined: a begin that waits has one suspended frame, not two.
            val started = start()
            return if (started === this) lendMessage() else started
        }

        private fun lendMessage(): Any {
            rest = Rest.Skipped
            messageLease = Leases.lend(ReadBuffer.EMPTY_BUFFER, stripe)
            return this
        }

        /** The block is done: the message is no longer lent. What it left unread is skipped by the next begin, unless its wait ended. */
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
         * (or the message passed the limit) before the message got its last piece; [MessageEnd.Whole] when that was read before; or [isNotNow],
         * after which [nextPieceWaiting] is called. The piece stays the engine's until [pieceDone].
         */
        @InternalIoApi
        fun nextPieceNow(): Any {
            pieceDone()
            return if (held.size > 0) heldAgain() else arrivedNow()
        }

        /** After [nextPieceNow] answered not-now: the same, waiting. Never not-now; [MessageEnd.NotYet] when the call's wait is over. */
        @InternalIoApi
        suspend fun nextPieceWaiting(): Any {
            lookAtTheCaller()
            waits()
            val got = pieces.next(wait)
            waited()
            return pieceAnswer(accept(got))
        }

        /** The next piece of the engine's, what is [held] left where it is. */
        private fun arrivedNow(): Any {
            if (phase == Phase.Between) return alreadyOver()
            if (idledLong()) return NotNow
            val got = if (head !== NoPiece) head.also { head = NoPiece } else pieces.now()
            return if (got === NotNow) NotNow else pieceAnswer(accept(got))
        }

        /** Nothing more is of this message: what the engine has next is another's. */
        private fun alreadyOver(): MessageEnd = if (over === NotOver) MessageEnd.Whole else MessageEnd.Cut(over as End)

        /** What a whole read left of the message, lent as a piece of it. */
        private fun heldAgain(): Any {
            val bytes = held.takeFirst()
            if (!bytes.hasRemaining()) return leftMeanwhile()
            again.set(NoPiece, bytes, Boundary.More)
            current = again
            return Boundary.More
        }

        /** The channel was left while a part of the message waited: that part is gone, and no message is made of the rest. */
        private fun leftMeanwhile(): MessageEnd.Cut {
            over = LinkFailures.weClosed
            ended()
            return MessageEnd.Cut(LinkFailures.weClosed)
        }

        /**
         * The message's bytes in one buffer of [factory]; what came of it stays [held] when the wait for the rest ends. [PartAlreadyRead] when a
         * block was lent a piece of it before, or it was read to its end.
         */
        internal suspend fun whole(factory: BufferFactory): Outcome<PlatformBuffer, MessageNotRead> {
            if (phase == Phase.Between || seen == Seen.Pieces) {
                return Outcome.failed(if (over === NotOver) PartAlreadyRead else over as End)
            }
            while (true) {
                pieceDone()
                var step = arrivedNow()
                if (step === NotNow) step = nextPieceWaiting()
                when (step) {
                    is MessageEnd.Cut -> return Outcome.failed(step.end)
                    is MessageEnd.NotYet -> return Outcome.failed(step.why)
                    Boundary.End -> {
                        val whole = factory.allocate((held.size + pieceBytes().remaining()).bytes)
                        if (held.size > 0 && held.moveTo(whole) == HeldPart.Taken.Left) {
                            whole.freeIfNeeded()
                            return Outcome.failed(leftMeanwhile().end)
                        }
                        whole.write(pieceBytes())
                        pieceDone()
                        whole.resetForRead()
                        return Outcome.ok(whole)
                    }
                    else -> held.add(pieceBytes())
                }
            }
        }

        /** The call waits for the engine from now on: a cancel in the wait leaves the message whole for the next read, if no block saw a part of it. */
        private fun waits() {
            rest = if (seen == Seen.Nothing) Rest.GoesOn else Rest.Skipped
            if (wait.isFinite()) mark = clock.now().raw
        }

        private fun waited() {
            if (wait.isFinite()) charge()
        }

        /** Takes the time since [mark] off the call's wait. */
        private fun charge() {
            val now = clock.now().raw
            val left = wait - (now - mark).nanoseconds
            wait = if (left.isPositive()) left else Duration.ZERO
            mark = now
        }

        /** Another piece in a row that brought nothing: whether the run of them has used up the call's wait. */
        private fun idledOut(): Boolean {
            if (idle++ == 0 && wait.isFinite()) mark = clock.now().raw
            if (wait.isInfinite() || idle % IDLE_LOOK != 0) return false
            charge()
            return wait == Duration.ZERO
        }

        /** Whether a call with no deadline is due to look at its caller: the engine always has a piece, so nothing else makes it. */
        private fun idledLong(): Boolean = idle >= IDLE_LOOK && wait.isInfinite()

        private suspend inline fun lookAtTheCaller() {
            if (!idledLong()) return
            idle = 0
            currentCoroutineContext().ensureActive()
        }

        private fun pieceAnswer(step: Any): Any {
            if (step is MessageEnd) return step
            if (step is Failure) {
                rest = Rest.GoesOn
                return if (step is DeadlinePassed) MessageEnd.NotYet(step) else MessageEnd.Cut(UnnamedFailures.lost("receive", step))
            }
            rest = Rest.Skipped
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
            idle = 0
            while (true) {
                if (idledLong()) return NotNow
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

        /** After [nextStreamBytesNow] answered not-now: the same, waiting at most [waitFor] in all. Never not-now. */
        @InternalIoApi
        suspend fun nextStreamBytes(waitFor: Duration): Any {
            wait = waitFor
            idle = 0
            while (true) {
                lookAtTheCaller()
                if (phase == Phase.Between) {
                    val started = start()
                    if (started !== this) return started
                }
                var got = head
                head = NoPiece
                if (got === NoPiece) {
                    if (wait.isFinite()) mark = clock.now().raw
                    got = pieces.next(wait)
                    waited()
                }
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
            // A piece with no bytes took nothing of the message: the rest is still the whole.
            if (pieceBytes().hasRemaining()) seen = Seen.Pieces
            pieceLease = Leases.lend(pieceBytes(), stripe)
            return Lent(pieceLease)
        }

        /** The piece is done: the lease ends and the engine takes its buffer back. Safe to call with none lent. */
        @InternalIoApi
        fun pieceDone() {
            if (current === NoPiece) return
            val bytes = pieceBytes()
            val ours = current === again
            current = NoPiece
            if (pieceLease != NOT_LENT) {
                val lease = pieceLease
                pieceLease = NOT_LENT
                Leases.end(lease)
            }
            if (ours) bytes.freeIfNeeded() else pieces.giveBack(bytes)
        }

        /** Hands a buffer the engine gave the stream view back to the engine: for a stream view whose chunk is done. */
        @InternalIoApi
        fun release(bytes: ReadBuffer) = pieces.giveBack(bytes)

        /** The first piece of the next message without waiting: this once it is held (the message is then under way), the [Failure], or not-now. */
        private fun startNow(): Any {
            if (over !== NotOver) return over
            if (phase == Phase.InMessage && rest == Rest.GoesOn) {
                val next = pieces.now()
                return if (next === NotNow) NotNow else goOn(next)
            }
            held.clear()
            while (phase == Phase.InMessage) {
                if (idledLong()) return NotNow
                val skipped = if (head !== NoPiece) head.also { head = NoPiece } else pieces.now()
                if (skipped === NotNow) return NotNow
                val stopped = skip(skipped)
                if (stopped is Failure) return stopped
            }
            if (over !== NotOver) return over
            val first = pieces.now()
            return if (first === NotNow) NotNow else open(first)
        }

        private suspend inline fun start(): Any {
            if (over !== NotOver) return over
            if (wait.isFinite()) mark = clock.now().raw
            if (phase == Phase.InMessage && rest == Rest.GoesOn) {
                val next = pieces.next(wait)
                waited()
                return goOn(next)
            }
            while (phase == Phase.InMessage) {
                lookAtTheCaller()
                val skipped = if (head !== NoPiece) head.also { head = NoPiece } else pieces.next(wait)
                waited()
                val stopped = skip(skipped)
                if (stopped is Failure) return stopped
            }
            if (over !== NotOver) return over
            val first = pieces.next(wait)
            waited()
            return open(first)
        }

        /** The message whose read ended goes on with [next]: this, with the piece its [head]; or the [Failure], an [End] of the channel's cutting it. */
        private fun goOn(next: Any): Any {
            if (next is Failure) {
                if (next is End) ended()
                return noteFailure(next)
            }
            head = next
            anchor = next
            return this
        }

        /** No more comes of the message under way. */
        private fun ended() {
            phase = Phase.Between
            held.clear()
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
            total += piece.bytes.remaining()
            pieces.giveBack(piece.bytes)
            if (!limit.admits(total)) return pastTheLimit()
            if (piece.boundary == Boundary.End) phase = Phase.Between
            return if (idledOut()) LinkFailures.deadline else Unit
        }

        private fun open(first: Any): Any {
            if (first is Failure) return noteFailure(first)
            head = first
            anchor = first
            total = 0L
            idle = 0
            seen = Seen.Nothing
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
                return MessageEnd.Cut(pastTheLimit())
            }
            if (piece.boundary == Boundary.End) {
                phase = Phase.Between
            } else if (piece.bytes.hasRemaining()) {
                idle = 0
            } else if (idledOut()) {
                pieces.giveBack(piece.bytes)
                return LinkFailures.deadline
            }
            return piece
        }

        /** The message is larger than the channel takes, read or skipped: the channel is over, for the peer too. */
        private fun pastTheLimit(): End.Overrun {
            val overrun = End.Overrun(Limit.MessageBytes, limit.size.inWholeBytes)
            over = overrun
            ended()
            pieces.stop(overrun)
            return overrun
        }

        /** The channel's end stays; a wait that passed leaves it readable. */
        @IgnorableReturnValue
        private fun noteFailure(failure: Failure): Failure {
            if (failure is End) over = failure
            return failure
        }

        /** An [End] cuts the message under way; a wait that passed is answered as it is, leaving the message and the channel as they were. */
        private fun cutBy(failure: Failure): Any {
            noteFailure(failure)
            if (failure !is End) return failure
            ended()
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

            /** How many pieces that brought nothing go by between two looks at the clock. */
            const val IDLE_LOOK = 64
        }
    }

/**
 * Waits for the channel's next message, lends it to [block] and answers what it made. The message is valid only inside [block]:
 * read its pieces with [readEach] or keep it with [readAll].
 *
 * [policy] bounds what this call waits, in all: for the message and for the pieces of it that [block] reads. Only waiting counts, not what
 * [block] does with a piece, and what has arrived is taken however little of the wait is left.
 *
 * A wait that ends loses nothing. When the deadline passes inside a message, the read in [block] says so ([MessageEnd.NotYet], and
 * [readAll] the [com.ditchoom.outcome.DeadlinePassed]), and the next [receive] lends the same message again: [readAll] answers all of it,
 * [readEach] the pieces it has not lent yet. A cancelled wait is the same, unless a piece of the message was lent already: its beginning
 * went with the caller that left, so the rest is skipped. Once a piece was lent, no [readAll] has the message: it answers
 * [PartAlreadyRead], never the rest as the whole.
 *
 * ```kotlin given="channel: MessageIn<*>"
 * val text = channel.receive { readAll().orReturn { return Outcome.failed(it) } }
 * ```
 *
 * The failure is the [End] the channel came to, or [com.ditchoom.outcome.DeadlinePassed], after which the channel can be read
 * again. What [block] left unread of the message is skipped; it counts against [MessageIn.maxMessage] all the same.
 */
suspend inline fun <K, R> MessageIn<K>.receive(
    policy: Deadline = readPolicy,
    block: ReceivedMessage<K>.() -> R,
): Outcome<R, TransferFailed> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    val message = scopedMessages
    var began = message.beginNow(policy)
    if (message.isNotNow(began)) began = message.beginWaiting()
    if (began is Failure) return Outcome.failed(transferFailed(began))
    try {
        return Outcome.ok(message.block())
    } finally {
        message.done()
    }
}

/**
 * [receive] again and again until the channel ends, and answers how it did. A bounded [policy] is each
 * receive's own, and one that passes before a message, or more of one, came ends the loop as [End.Lost] with
 * [com.ditchoom.outcome.LossKind.IdleTimeout]; the channel is still open then. A receive that failed otherwise ends it as
 * [End.Lost] with that failure as its cause.
 */
suspend inline fun <K> MessageIn<K>.receiveEach(
    policy: Deadline = Deadline.UntilClosed,
    each: ReceivedMessage<K>.() -> Unit,
): End {
    while (true) receive(policy, each).fold({ }, { return it.asLoopEnd() })
}

/**
 * Reads the message piece by piece, each lent in place to [each] with its [Boundary]: no copy, valid only while [each] runs. The
 * answer is [MessageEnd.Whole] once the piece with [Boundary.End] was read, [MessageEnd.Cut] when the channel ended first, or
 * [MessageEnd.NotYet] when the wait of the [receive] ended first: the next one goes on with the pieces after these. It is never half a message with nothing to say so.
 *
 * ```kotlin given="message: ReceivedMessage<*>, out: ByteOut"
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
 * cut off answers the end that cut it; one over the channel's limit answers [End.Overrun]. When the wait of the [receive] ends first the
 * answer is [com.ditchoom.outcome.DeadlinePassed], and the channel keeps what came, in its own memory, for the [readAll] of the next one.
 * A message that a [readEach] was lent a piece with bytes of, in this [receive] or the one before, or that was read to its end, answers [PartAlreadyRead]
 * (an empty piece took nothing of it). To look at the beginning first and go on, do not ask for the whole afterwards: read the rest with [readEach] as well,
 * and keep what is needed of each piece (`copy()` or `retain()`), or have the channel as a stream and read on it.
 */
suspend fun <K> ReceivedMessage<K>.readAll(factory: BufferFactory = BufferFactory.Default): Outcome<PlatformBuffer, MessageNotRead> =
    whole(factory)

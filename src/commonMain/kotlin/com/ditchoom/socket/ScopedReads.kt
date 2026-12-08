package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.socket.io.ChunkReads
import com.ditchoom.socket.io.HeldChunk
import com.ditchoom.socket.io.HeldFrames
import com.ditchoom.socket.io.LeaseTable
import com.ditchoom.socket.io.Leases
import com.ditchoom.socket.io.NotNow
import com.ditchoom.socket.io.ReadTurn
import com.ditchoom.socket.io.UnusedBytes
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A link's scoped reads: what the [ByteIn] verbs are inlined over. It gives the reading turn to one read at a time, lends
 * its bytes to the read's block, and keeps what that left unread for the next read.
 *
 * Each verb starts with a call that does not suspend and, only when that answers "not now", makes one that does: a read
 * whose bytes are there allocates nothing.
 */
@InternalSocketApi
class ScopedReads internal constructor(
    private val source: ChunkReads,
    private val leases: LeaseTable = Leases,
) {
    private val stripe = leases.stripe()

    // Everything below belongs to whoever has the turn.
    private val held = HeldChunk(source)
    private val turn = ReadTurn(held)
    private val frames = HeldFrames(held)
    private val unused = UnusedBytes()

    @Volatile
    private var ending: Ending = Ending.None

    /** The lease of the read whose block runs; stale otherwise. */
    private var open = Lent(0)

    /** The bytes lent to the read that has the turn. */
    @PublishedApi internal val lent: Lent get() = open

    /** What the receive that has the turn decoded. */
    @PublishedApi internal val decoded: Any? get() = frames.value

    /** How the link's reads ended: once they did, every later read answers the same. */
    private sealed interface Ending {
        data object None : Ending

        sealed interface Over : Ending {
            val end: End
        }

        /** The link gives no more bytes; those held are still read. */
        class OfLink(
            override val end: End,
        ) : Over

        /** The link's bytes cannot be read on: where the next message starts is not known, or nobody uses them. None is lent again. */
        class OfBytes(
            override val end: End,
        ) : Over
    }

    /** Takes the turn and at least [atLeast] bytes: this, with them [lent]; the [Failure] why not; or [isNotNow]. */
    @PublishedApi
    internal fun takeNow(atLeast: Int): Any {
        if (!turn.start()) return LinkFailures.weClosed
        return within { look(atLeast) }
    }

    /** After [takeNow] answered [isNotNow]: the same, waiting as [policy] allows. Never [isNotNow]. */
    @PublishedApi
    internal suspend fun takeWaiting(
        policy: ReadPolicy,
        atLeast: Int,
    ): Any = waiting(policy) { look(atLeast) }

    /** The read's block threw; [readDone] follows. */
    @PublishedApi
    internal fun blockThrew() = unused.threw()

    /** The read's block is done: what it left unread is the next read's. */
    @PublishedApi
    internal fun readDone() {
        leases.end(open.lease)
        unused.over(held.remaining)
        held.dropIfRead()
        turn.finish()
    }

    /** Takes the turn and one whole frame: this, with its value [decoded]; the [Failure] why not; or [isNotNow]. */
    @PublishedApi
    internal fun <D> frameNow(
        decoder: D,
        maxFrameBytes: Int,
    ): Any where D : Decoder<*>, D : FrameDetector {
        if (!turn.start()) return LinkFailures.weClosed
        return within { lookForFrame(decoder, maxFrameBytes) }
    }

    /** After [frameNow] answered [isNotNow]: the same, waiting as [policy] allows. Never [isNotNow]. */
    @PublishedApi
    internal suspend fun <D> frameWaiting(
        decoder: D,
        maxFrameBytes: Int,
        policy: ReadPolicy,
    ): Any where D : Decoder<*>, D : FrameDetector = waiting(policy) { lookForFrame(decoder, maxFrameBytes) }

    /** The receive's block is done: the frame is dropped, and what came after it is the next read's. */
    @PublishedApi
    internal fun frameDone() {
        leases.end(open.lease)
        leaveFrame()
        turn.finish()
    }

    @PublishedApi
    internal fun isNotNow(taken: Any): Boolean = taken === NotNow

    /** This side closed the link: reads from now answer it, and what is held goes back once no block uses it. */
    internal fun close() = turn.close()

    /** What a send that threw [thrown] came to: a link its reads already saw lost is closed for that, not by us. */
    internal fun sendFailure(thrown: SocketException): Failure {
        val failure = thrown.asFailure(ourSide)
        val seen = ending
        return if (failure === LinkFailures.weClosed &&
            ourSide == OurSide.Open &&
            seen is Ending.OfLink &&
            seen.end !== End.PeerFinished
        ) {
            seen.end
        } else {
            failure
        }
    }

    private val ourSide: OurSide get() = turn.ourSide

    /**
     * The link's owned read: bytes a scoped read kept come first, copied, then what [read] answers. A link whose bytes
     * cannot be read on answers [ReadResult.Reset].
     *
     * @throws ReadInProgress while a scoped read, its block included, has the turn.
     */
    internal suspend inline fun owned(read: () -> ReadResult): ReadResult =
        when (val kept = kept()) {
            is Kept.Answer -> kept.read
            Kept.None -> read()
        }

    internal sealed interface Kept {
        data object None : Kept

        class Answer(
            val read: ReadResult,
        ) : Kept
    }

    internal fun kept(): Kept =
        when (turn.now) {
            ReadTurn.State.Reading -> throw ReadInProgress()
            ReadTurn.State.Keeping -> if (turn.start()) Kept.Answer(copyKept()) else Kept.None
            ReadTurn.State.Free -> if (ending is Ending.OfBytes) Kept.Answer(ReadResult.Reset) else Kept.None
            ReadTurn.State.Ending, ReadTurn.State.Closed -> Kept.None
        }

    private fun copyKept(): ReadResult =
        try {
            val own = BufferFactory.Default.allocate(held.remaining)
            own.write(held.bytes)
            own.resetForRead()
            ReadResult.Data(own)
        } finally {
            held.drop()
            unused.used()
            turn.finish()
        }

    /** An owned read got [bytes] just as it was cancelled: they are the next read's, or go back once the link closed. */
    internal fun keep(bytes: ReadBuffer) {
        if (!turn.start()) return source.giveBack(bytes)
        held.add(bytes)
        turn.finish()
    }

    private fun look(atLeast: Int): Any {
        while (true) {
            when (val now = ending) {
                is Ending.Over -> return lookAtTheLast(atLeast, now.end)
                Ending.None -> Unit
            }
            if (held.remaining >= maxOf(atLeast, unused.needed)) {
                unused.lend(held.remaining)
                return lend()
            }
            if (unused.needed > MOST_UNUSED) return unreadable(End.Overrun(Limit.HeldBytes, MOST_UNUSED.toLong()))
            val got = more()
            if (got !== this) return got
        }
    }

    /** No more bytes come, for [end]: those held are lent while a block uses some, and once more when it does not. */
    private fun lookAtTheLast(
        atLeast: Int,
        end: End,
    ): Any {
        if (end is End.ByUs || held.remaining < maxOf(atLeast, 1) || !unused.lastRunIsLeft) return end
        unused.lendLast(held.remaining)
        return lend()
    }

    private fun lend(): Any {
        open = Lent(leases.lend(held.bytes, stripe))
        return this
    }

    private fun <D> lookForFrame(
        decoder: D,
        maxFrameBytes: Int,
    ): Any where D : Decoder<*>, D : FrameDetector {
        while (true) {
            when (frames.find(decoder, maxFrameBytes)) {
                HeldFrames.Next.Whole -> return decode(decoder)
                HeldFrames.Next.TooLong -> return unreadable(End.Overrun(Limit.MessageBytes, maxFrameBytes.toLong()))
                HeldFrames.Next.Endless -> return unreadable(LinkFailures.endless)
                HeldFrames.Next.Partial -> Unit
            }
            when (val now = ending) {
                is Ending.Over -> return truncated(now.end)
                Ending.None -> Unit
            }
            val got = more()
            if (got !== this) return got
        }
    }

    /** Decodes the frame found: this, or why the decoder would not have it, with the frame skipped. */
    private fun decode(decoder: Decoder<*>): Any {
        frames.enter()
        lend()
        try {
            frames.decode(decoder, open.lease)
            return this
        } catch (thrown: Throwable) {
            leases.end(open.lease)
            leaveFrame()
            // The decoder saw only the peer's bytes, so what it threw is about them, unless it used another read's.
            if (thrown !is Exception || thrown is CancellationException || thrown is LentAfterScope) throw thrown
            return DecodeRejected(thrown)
        }
    }

    private fun leaveFrame() {
        frames.leave()
        unused.used()
    }

    /** The end of a receive: the peer may have finished inside a frame. */
    private fun truncated(end: End): End =
        if (end === End.PeerFinished && held.remaining > 0) {
            End.Truncated(FrameKind.None, frames.size.toLong(), held.remaining.toLong())
        } else {
            end
        }

    /** One look at the link: this once there is something new (bytes, or its end in [ending]), else why not, or [NotNow]. */
    private fun more(): Any =
        when (val got = source.now()) {
            is ReadBuffer -> this.also { held.add(got) }
            is SocketException -> ended(got.asFailure(ourSide))
            is Throwable -> throw got
            else -> got
        }

    /** The link answered [failure]: this, with the [ending] noted, when it is an end. */
    private fun ended(failure: Failure): Any {
        if (failure !is End) return failure
        ending = Ending.OfLink(failure)
        return this
    }

    /** The link's bytes cannot be read on: they go back, and every later read answers [end]. */
    private fun unreadable(end: End): End {
        held.drop()
        ending = Ending.OfBytes(end)
        return end
    }

    /** Runs [look] with the turn: it is kept while bytes are lent or the read must wait, and given back otherwise. */
    private inline fun within(look: () -> Any): Any {
        val got =
            try {
                look()
            } catch (thrown: Throwable) {
                turn.finish()
                throw thrown
            }
        if (got is Failure) turn.finish()
        return got
    }

    private suspend inline fun waiting(
        policy: ReadPolicy,
        look: () -> Any,
    ): Any {
        val deadline = policy.toDeadline()
        val began = TimeSource.Monotonic.markNow()
        return within {
            var got: Any = NotNow
            while (got === NotNow) {
                val left = if (deadline.isInfinite()) deadline else maxOf(deadline - began.elapsedNow(), Duration.ZERO)
                got =
                    try {
                        arrived(source.next(left))
                    } catch (e: SocketException) {
                        ended(e.asFailure(ourSide))
                    } catch (e: CancellationException) {
                        keepLate()
                        throw e
                    }
                if (got === this) got = look()
            }
            got
        }
    }

    private fun arrived(read: ReadResult): Any =
        when (read) {
            is ReadResult.Data -> this.also { held.add(read.buffer) }
            ReadResult.End -> ended(End.PeerFinished)
            ReadResult.Reset -> ended(LinkFailures.peerReset)
        }

    /** The wait was cancelled just as its bytes came: they are the next read's. */
    private fun keepLate() {
        val late = source.late()
        if (late.hasRemaining()) held.add(late)
    }

    private companion object {
        /** The most bytes held for a block that uses none of them. */
        const val MOST_UNUSED = DEFAULT_MAX_FRAME_BYTES
    }
}

/** [receive] was given a decoder whose `peekFrameSize` cannot tell where a frame ends in a stream. */
class DecoderFindsNoFrames internal constructor() : IllegalStateException()

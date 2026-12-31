@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.HeldFrames
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.UnusedBytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LimitExceeded
import com.ditchoom.outcome.NotDecoded
import com.ditchoom.sansio.Clock
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The [ScopedReads] of a link that keeps unread bytes in its own buffer: a read is lent that buffer and gives it back when
 * its block ends, so nothing is copied, kept bytes included. Only at the link's end, when fewer bytes are kept than a read
 * asked for, are they copied out, joined with what the end still held.
 */
@InternalIoApi
abstract class InPlaceReads<A : Any> protected constructor(
    /** The most bytes kept for a block that uses none of them. */
    private val mostUnused: ByteCount = DEFAULT_MAX_FRAME_BYTES,
) : ScopedReads() {
    /**
     * The clock a bounded wait is measured on: the one its connection was configured with, so a simulation's virtual time
     * moves it. A property the link answers from what it already holds, not a constructor parameter: a link is made per
     * stream, and a reference held in every one is bytes in every stream.
     */
    protected abstract val clock: Clock

    /** Waits at most [wait] until the link has [atLeast] bytes in one piece, or as many as its buffer holds; [settle] reads what this answers. */
    protected abstract suspend fun ask(
        atLeast: Int,
        wait: Duration,
    ): A

    /** What [asked] is: the [ReadBuffer] lent, [Short], or the [Failure] why there is none. Throws [ReadInProgress]. */
    protected abstract fun settle(asked: A): Any

    /** The bytes [settle] answered are done with: the link keeps those after their position, with room for [need] in one piece. */
    protected abstract fun giveBack(
        bytes: ReadBuffer,
        need: Int,
    )

    /** The link says another read has its bytes. */
    protected fun readInProgress(): Nothing = throw ReadInProgress()

    /** The end this side made of the link's reads, or [otherwise]. */
    protected fun endedByUs(otherwise: () -> Nothing): End =
        when (val end = ending) {
            is End.ByUs -> end
            else -> otherwise()
        }

    /** The link's bytes cannot be read on. */
    protected abstract fun unreadable()

    /** The most bytes the link's buffer holds in one piece. */
    protected abstract val mostBytes: ByteCount

    /** The link ended and keeps fewer bytes than were asked for. */
    protected object Short

    /** [NotNow] until the link's reads ended, then the [End] every later read answers. */
    @Volatile
    private var ending: Any = NotNow

    /** Made by the first read: a link nobody reads holds nothing. */
    private lateinit var scope: Scope

    /** The one reader's state. */
    private class Scope {
        val stripe = Leases.stripe()

        /** What the link kept at its end, copied out. */
        var rest: ReadBuffer = ReadBuffer.EMPTY_BUFFER

        /** The bytes lent to the block that runs, empty while none does; [open] is their lease, and [lent] how many they were. */
        var out: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        var open = Lent(0)
        var lent = 0

        /** Made by the first block that leaves bytes; until then every block used all of its. */
        private lateinit var unusedBytes: UnusedBytes

        /** Made by the first receive. */
        private lateinit var heldFrames: HeldFrames

        val needed: Int get() = if (::unusedBytes.isInitialized) unusedBytes.needed else 1

        fun unused(): UnusedBytes {
            if (!::unusedBytes.isInitialized) unusedBytes = UnusedBytes().also { it.lend(lent) }
            return unusedBytes
        }

        /**
         * The clock's reading as the read in flight began its wait: kept here, not in the read's own frame, which would
         * carry it through the suspension in every read's continuation, bounded or not. A link has one reader at a time.
         */
        var began: Long = 0L

        /** A block runs on [bytes] bytes. */
        fun lend(bytes: Int) {
            lent = bytes
            if (::unusedBytes.isInitialized) unusedBytes.lend(bytes)
        }

        /** The block left [left] bytes. */
        fun over(left: Int) {
            if (left > 0 || ::unusedBytes.isInitialized) unused().over(left)
        }

        fun used() {
            if (::unusedBytes.isInitialized) unusedBytes.used()
        }

        fun frames(): HeldFrames {
            if (!::heldFrames.isInitialized) heldFrames = HeldFrames()
            return heldFrames
        }
    }

    private fun scoped(): Scope {
        if (!::scope.isInitialized) scope = Scope()
        return scope
    }

    final override val lent: Lent get() = scope.open

    final override val decoded: Any? get() = scope.frames().value

    /** This side ended the link's reads. */
    protected fun weEnded(end: End.ByUs) {
        ending = end
    }

    final override fun takeNow(atLeast: Int): Any =
        when (val end = ending) {
            is End -> last(atLeast, end)
            else -> NotNow
        }

    final override suspend fun takeWaiting(
        policy: Deadline,
        atLeast: Int,
    ): Any {
        val scope = scoped()
        val need = maxOf(atLeast, scope.needed)
        if (scope.needed.bytes > mostUnused) return over(End.Overrun(Limit.HeldBytes, mostUnused.inWholeBytes))
        // Asked for more than it can hold in one piece, the link could only answer with less: never asked, whatever [mostUnused] is.
        if (need.bytes > mostBytes) return LimitExceeded(Limit.HeldBytes, need.toLong(), mostBytes.inWholeBytes)
        // A wait at the end was cancelled part way: the rest is still to come.
        if (scope.rest.hasRemaining()) return restOf(atLeast)
        scope.began = beganOf(policy.toDuration())
        // No local holds the bound: one named here is spilled into this call's continuation across the wait, in every read.
        val got = settle(ask(need, policy.toDuration()))
        return when {
            got is ReadBuffer && got.remaining() >= need -> lendMore(got)
            got is Failure -> ended(got)
            else -> takeMore(got, atLeast, need, policy)
        }
    }

    /** [takeWaiting], whose first look [first] was not enough. */
    private suspend fun takeMore(
        first: Any,
        atLeast: Int,
        need: Int,
        policy: Deadline,
    ): Any {
        var got = first
        while (true) {
            when {
                got is ReadBuffer -> if (got.remaining() >= need) return lendMore(got) else giveBack(got, need)
                got === Short -> return restOf(atLeast)
                else -> return ended(got as Failure)
            }
            got = settle(ask(need, leftOf(policy.toDuration(), scope.began)))
        }
    }

    /** The link ended with fewer bytes than [atLeast] kept, or than a block that used none was shown. */
    private suspend fun restOf(atLeast: Int): Any =
        when (val end = gathered()) {
            is End -> last(atLeast, end)
            else -> end
        }

    /** No more bytes come, for [end]: the [rest] is lent while a block uses some, and once more when it does not. */
    private fun last(
        atLeast: Int,
        end: End,
    ): Any {
        if (end is End.ByUs) return end
        val scope = scoped()
        noBlock()
        val rest = scope.rest
        if (rest.remaining() < maxOf(atLeast, 1) || !scope.unused().lastRunIsLeft) return end
        scope.lent = rest.remaining()
        scope.unused().lendLast(rest.remaining())
        return lend(rest)
    }

    final override fun blockThrew() = scope.unused().threw()

    final override fun readDone() {
        Leases.end(scope.open.lease)
        scope.over(scope.out.remaining())
        release(minOf(scope.needed, mostBytes.toIntClamped()))
    }

    final override fun <D> frameNow(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector =
        when (val end = ending) {
            is End -> lastFrame(decoder, maxFrameBytes, end)
            else -> NotNow
        }

    final override suspend fun <D> frameWaiting(
        decoder: D,
        maxFrameBytes: ByteCount,
        policy: Deadline,
    ): Any where D : Decoder<*>, D : FrameDetector {
        if (scoped().rest.hasRemaining()) return restOfFrames(decoder, maxFrameBytes)
        scope.began = beganOf(policy.toDuration())
        var got = settle(ask(1, policy.toDuration()))
        if (got is ReadBuffer) {
            got = frameIn(got, decoder, maxFrameBytes)
            if (got !== NotNow) return got
        }
        return if (got is Failure) ended(got) else frameMore(got, decoder, maxFrameBytes, policy)
    }

    /** [frameWaiting], whose first look was not enough: part of a frame is kept, or [first] says the link ended. */
    private suspend fun <D> frameMore(
        first: Any,
        decoder: D,
        maxFrameBytes: ByteCount,
        policy: Deadline,
    ): Any where D : Decoder<*>, D : FrameDetector {
        var got = first
        while (true) {
            if (got === NotNow) got = settle(ask(scope.frames().size, leftOf(policy.toDuration(), scope.began)))
            when (got) {
                is ReadBuffer -> {
                    got = frameIn(got, decoder, maxFrameBytes)
                    if (got !== NotNow) return got
                }
                Short -> return restOfFrames(decoder, maxFrameBytes)
                else -> return ended(got as Failure)
            }
        }
    }

    private suspend fun <D> restOfFrames(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector =
        when (val end = gathered()) {
            is End -> lastFrame(decoder, maxFrameBytes, end)
            else -> end
        }

    private fun <D> lastFrame(
        decoder: D,
        maxFrameBytes: ByteCount,
        end: End,
    ): Any where D : Decoder<*>, D : FrameDetector {
        if (end is End.ByUs) return end
        val scope = scoped()
        noBlock()
        val rest = scope.rest
        if (!rest.hasRemaining()) return end
        val got = frameIn(rest, decoder, maxFrameBytes)
        return when {
            got !== NotNow -> got
            end === End.PeerFinished -> End.Truncated(FrameKind.None, scope.frames().size.toLong(), rest.remaining().toLong())
            else -> end
        }
    }

    /** The first frame in [bytes], decoded and lent; the [Failure] of one that cannot be; or [NotNow], the bytes given back for more. */
    private fun <D> frameIn(
        bytes: ReadBuffer,
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector {
        val most = minOf(maxFrameBytes, mostBytes)
        val frames = scope.frames()
        scope.out = bytes
        val next =
            try {
                frames.find(bytes, decoder, most)
            } catch (thrown: Throwable) {
                release(1)
                throw thrown
            }
        return when (next) {
            HeldFrames.Next.Whole -> decode(bytes, decoder)
            HeldFrames.Next.TooLong -> over(End.Overrun(Limit.MessageBytes, most.inWholeBytes))
            HeldFrames.Next.Endless -> over(LinkFailures.endless)
            HeldFrames.Next.Partial -> NotNow.also { release(frames.size) }
        }
    }

    private fun decode(
        bytes: ReadBuffer,
        decoder: Decoder<*>,
    ): Any {
        val frames = scope.frames()
        frames.enter(bytes)
        lend(bytes)
        try {
            frames.decode(bytes, decoder, scope.open.lease)
            return this
        } catch (thrown: Throwable) {
            frameDone()
            // The decoder saw only the peer's bytes, so what it threw is about them, unless it used another read's.
            if (thrown !is Exception || thrown is CancellationException || thrown is LentAfterScope) throw thrown
            return NotDecoded(thrown)
        }
    }

    final override fun frameDone() {
        Leases.end(scope.open.lease)
        scope.frames().leave(scope.out)
        scope.used()
        release(1)
    }

    private fun lendMore(bytes: ReadBuffer): Any {
        scope.lend(bytes.remaining())
        return lend(bytes)
    }

    private fun lend(bytes: ReadBuffer): Any {
        scope.out = bytes
        scope.open = Lent(Leases.lend(bytes, scope.stripe))
        return this
    }

    /** The bytes that are [out] are the link's again, or stay the [rest]. */
    private fun release(need: Int) {
        val scope = scope
        val bytes = scope.out
        scope.out = ReadBuffer.EMPTY_BUFFER
        if (bytes !== scope.rest) giveBack(bytes, need)
    }

    private fun noBlock() {
        if (scope.out !== ReadBuffer.EMPTY_BUFFER) throw ReadInProgress()
    }

    /** A look answered [failure], which every later one does if it is an end. */
    private fun ended(failure: Failure): Failure {
        if (failure is End && ending === NotNow) ending = failure
        return failure
    }

    /** The link's bytes cannot be read on, for [end]: those held go, and every later read answers it. */
    private fun over(end: End): End {
        val out = scope.out
        if (out !== ReadBuffer.EMPTY_BUFFER) {
            out.position(out.limit())
            release(1)
        }
        scope.rest = ReadBuffer.EMPTY_BUFFER
        // Last: the link's stop says this side ended it.
        unreadable()
        ending = end
        return end
    }

    /** Copies what the ended link keeps to the [rest], and answers its end. A cancelled wait loses none of it. */
    private suspend fun gathered(): Failure {
        while (true) {
            val got = settle(ask(1, Duration.INFINITE))
            if (got !is ReadBuffer) return ended(got as Failure)
            val joined = BufferFactory.managed().allocate((scope.rest.remaining() + got.remaining()).bytes)
            joined.write(scope.rest)
            joined.write(got)
            joined.resetForRead()
            scope.rest = joined
            giveBack(got, 1)
        }
    }

    /** The clock's reading as a [bound] starts, which [leftOf] measures from; none is read for a read with no bound. */
    private fun beganOf(bound: Duration): Long = if (bound.isInfinite()) 0L else clock.now().raw

    /** What is left of [bound], which began at [began], now. */
    private fun leftOf(
        bound: Duration,
        began: Long,
    ): Duration {
        if (bound.isInfinite()) return bound
        val left = bound - (clock.now().raw - began).nanoseconds
        return if (left.isNegative()) Duration.ZERO else left
    }
}

@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.io.ScopedReads
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.Deadline
import com.ditchoom.io.DecodeRejected
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.OurSide
import com.ditchoom.io.ReadInProgress
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.HeldChunk
import com.ditchoom.io.chunk.HeldFrames
import com.ditchoom.io.chunk.LeaseTable
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.ReadTurn
import com.ditchoom.io.chunk.UnusedBytes
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeSource

/** The [ScopedReads] of a link that answers one buffer after another: what a read left is kept here, and joined by copy. */
@InternalSocketApi
class ChunkedReads(
    private val source: ChunkReads,
    private val leases: LeaseTable = Leases,
    /** The most bytes held for a block that uses none of them. */
    var mostUnused: ByteCount = DEFAULT_MAX_FRAME_BYTES,
) : ScopedReads() {
    private val stripe = leases.stripe()

    // Everything below belongs to whoever has the turn.
    private val held = HeldChunk(source)
    private val turn = ReadTurn(held)
    private val frames = HeldFrames()
    private val unused = UnusedBytes()

    @Volatile
    private var ending: Ending = Ending.None

    /** What this link counts for its observer: [LinkTally.Off] unless one watches. Set once, before the link is handed out. */
    internal var tally: LinkTally = LinkTally.Off
        private set

    /** Counts this link's bytes from now on, and tells its end to [watch] as about [at] when it closes. */
    @InternalSocketApi
    fun observe(
        watch: Watch,
        at: Where.Link,
    ) {
        if (watch !is Watch.On) return
        tally = LinkTally.On(LinkEnd().also { it.arm(watch, at) })
    }

    /** The link's handler threw [cause]: its end is [End.Threw], told now, before the close that follows. */
    @InternalSocketApi
    fun threw(cause: Throwable) {
        val counted = tally
        if (counted is LinkTally.On) counted.told(End.Threw(cause))
    }

    /** The lease of the read whose block runs; stale otherwise. */
    private var open = Lent(0)

    override val lent: Lent get() = open

    override val decoded: Any? get() = frames.value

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

    override fun takeNow(atLeast: Int): Any {
        if (!turn.start()) return LinkFailures.weClosed
        return within { look(atLeast) }
    }

    override suspend fun takeWaiting(
        policy: Deadline,
        atLeast: Int,
    ): Any = waiting(policy) { look(atLeast) }

    override fun blockThrew() = unused.threw()

    override fun readDone() {
        leases.end(open.lease)
        unused.over(held.remaining)
        held.dropIfRead()
        turn.finish()
    }

    override fun <D> frameNow(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector {
        if (!turn.start()) return LinkFailures.weClosed
        return within { lookForFrame(decoder, maxFrameBytes) }
    }

    override suspend fun <D> frameWaiting(
        decoder: D,
        maxFrameBytes: ByteCount,
        policy: Deadline,
    ): Any where D : Decoder<*>, D : FrameDetector = waiting(policy) { lookForFrame(decoder, maxFrameBytes) }

    override fun frameDone() {
        leases.end(open.lease)
        leaveFrame()
        turn.finish()
    }

    override fun close() {
        turn.close()
        val counted = tally
        if (counted is LinkTally.On) {
            counted.told(
                when (val seen = ending) {
                    is Ending.Over -> seen.end
                    Ending.None -> LinkFailures.weClosed
                },
            )
        }
    }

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
     * cannot be read on answers [End.PeerReset].
     *
     * @throws ReadInProgress while a scoped read, its block included, has the turn.
     */
    @InternalSocketApi
    suspend inline fun owned(read: () -> Outcome<ReadBuffer>): Outcome<ReadBuffer> =
        when (val kept = kept()) {
            is Kept.Answer -> kept.read
            Kept.None -> read()
        }

    /**
     * [bytes], an owned read's, counted when an observer watches. Called inside the transport's read, after its own
     * resumption: counting here in [owned] measured +128 B a read under C2, observed or not (the read gains a frame).
     */
    internal fun counted(bytes: ReadBuffer): ReadBuffer {
        val counted = tally
        if (counted is LinkTally.On) counted.bytesIn.addAndFetch(bytes.remaining().toLong())
        return bytes
    }

    @InternalSocketApi
    sealed interface Kept {
        data object None : Kept

        class Answer(
            val read: Outcome<ReadBuffer>,
        ) : Kept
    }

    @PublishedApi
    internal fun kept(): Kept =
        when (turn.now) {
            ReadTurn.State.Reading -> throw ReadInProgress()
            ReadTurn.State.Keeping -> if (turn.start()) Kept.Answer(copyKept()) else Kept.None
            ReadTurn.State.Free -> if (ending is Ending.OfBytes) Kept.Answer(Outcome.failed(LinkFailures.peerReset)) else Kept.None
            ReadTurn.State.Ending, ReadTurn.State.Closed -> Kept.None
        }

    private fun copyKept(): Outcome<ReadBuffer> =
        try {
            val own = BufferFactory.Default.allocate(held.remaining.bytes)
            own.write(held.bytes)
            own.resetForRead()
            Outcome.ok(own)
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
            if (unused.needed.bytes > mostUnused) return unreadable(End.Overrun(Limit.HeldBytes, mostUnused.inWholeBytes))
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
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector {
        while (true) {
            when (frames.find(held.bytes, decoder, maxFrameBytes)) {
                HeldFrames.Next.Whole -> return decode(decoder)
                HeldFrames.Next.TooLong -> return unreadable(End.Overrun(Limit.MessageBytes, maxFrameBytes.inWholeBytes))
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
        frames.enter(held.bytes)
        lend()
        try {
            frames.decode(held.bytes, decoder, open.lease)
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
        frames.leave(held.bytes)
        held.dropIfRead()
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
            is ReadBuffer ->
                this.also {
                    counted(got)
                    held.add(got)
                }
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
        policy: Deadline,
        look: () -> Any,
    ): Any {
        val deadline = policy.toDuration()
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

    private fun arrived(read: Outcome<ReadBuffer>): Any =
        read.fold(
            ok = { buffer ->
                this.also {
                    counted(buffer)
                    held.add(buffer)
                }
            },
            no = { failure -> ended(failure) },
        )

    /** The wait was cancelled just as its bytes came: they are the next read's. */
    private fun keepLate() {
        val late = source.late()
        if (late.hasRemaining()) held.add(late)
    }
}

/** What an observed link counts: nothing ([Off]), or its bytes each way and its [end]. */
internal sealed class LinkTally {
    object Off : LinkTally()

    class On(
        val end: LinkEnd,
    ) : LinkTally() {
        val bytesIn = AtomicLong(0L)
        val bytesOut = AtomicLong(0L)

        /** The link ended with [end]: told once, with the counts so far. */
        fun told(end: End) = this.end.end(end, bytesIn.load(), bytesOut.load())
    }
}

/** The scoped reads of a link that answers [source]'s buffers. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedReads(
    source: ChunkReads,
    leases: LeaseTable = Leases,
    unreadBound: ByteCount = DEFAULT_MAX_FRAME_BYTES,
): ChunkedReads = ChunkedReads(source, leases, unreadBound)

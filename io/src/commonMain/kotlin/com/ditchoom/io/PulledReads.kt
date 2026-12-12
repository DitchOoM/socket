@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.HeldChunk
import com.ditchoom.io.chunk.HeldFrames
import com.ditchoom.io.chunk.LeaseTable
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.ReadTurn
import com.ditchoom.io.chunk.UnusedBytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The [ScopedReads] of a byte source that answers one buffer after another and ends with a typed [Failure], never an
 * exception: a file, an in-memory stream. What a read left is kept here, as in the transports' own reads, so every verb of
 * [ByteIn] behaves exactly as it does on a socket. This is the same read turn, lease and frame logic as a socket stream's,
 * without its observer or the socket exception types, which `io` may not name.
 *
 * [source] answers [End.PeerFinished] when the bytes are over, and any other [Failure] ends the reads the same way; a
 * [Throwable] it throws is a bug and is thrown on.
 */
@InternalIoApi
class PulledReads(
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

    /** The lease of the read whose block runs; stale otherwise. */
    private var open = Lent(0)

    override val lent: Lent get() = open

    override val decoded: Any? get() = frames.value

    private sealed interface Ending {
        data object None : Ending

        sealed interface Over : Ending {
            val end: End
        }

        /** The source gives no more bytes; those held are still read. */
        class OfSource(
            override val end: End,
        ) : Over

        /** The bytes cannot be read on: where the next message starts is not known. None is lent again. */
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

    override fun close() = turn.close()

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
            if (thrown !is Exception || thrown is CancellationException || thrown is LentAfterScope) throw thrown
            return DecodeRejected(thrown)
        }
    }

    private fun leaveFrame() {
        frames.leave(held.bytes)
        held.dropIfRead()
        unused.used()
    }

    /** The end of a receive: the source may have finished inside a frame. */
    private fun truncated(end: End): End =
        if (end === End.PeerFinished && held.remaining > 0) {
            End.Truncated(FrameKind.None, frames.size.toLong(), held.remaining.toLong())
        } else {
            end
        }

    /** One look at the source: this once there is something new (bytes, or its end in [ending]), else why not, or [NotNow]. */
    private fun more(): Any =
        when (val got = source.now()) {
            is ReadBuffer -> this.also { held.add(got) }
            is Throwable -> throw got
            else -> got
        }

    /** The source answered [failure]: this, with the [ending] noted, when it is an end. */
    private fun ended(failure: Failure): Any {
        if (failure !is End) return failure
        ending = Ending.OfSource(failure)
        return this
    }

    /** The bytes cannot be read on: they go back, and every later read answers [end]. */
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
            ok = { buffer -> this.also { held.add(buffer) } },
            no = { failure -> ended(failure) },
        )

    /** The wait was cancelled just as its bytes came: they are the next read's. */
    private fun keepLate() {
        val late = source.late()
        if (late.hasRemaining()) held.add(late)
    }
}

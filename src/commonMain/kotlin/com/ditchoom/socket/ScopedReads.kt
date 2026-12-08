package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameTooLargeException
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.socket.io.ChunkReads
import com.ditchoom.socket.io.HeldBytes
import com.ditchoom.socket.io.HeldChunk
import com.ditchoom.socket.io.LeaseTable
import com.ditchoom.socket.io.Leases
import com.ditchoom.socket.io.LentView
import com.ditchoom.socket.io.NotNow
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A link's scoped reads: what the [ByteIn] verbs are inlined over. It gives the reading turn to one read at a time, lends
 * its bytes to the read's block, and keeps what a [readKeeping] or a [receive] left for the next read.
 *
 * Each verb starts with a call that does not suspend and, only when that answers "not now", makes one that does: a read
 * whose bytes are there allocates nothing.
 */
@OptIn(ExperimentalAtomicApi::class)
@InternalSocketApi
class ScopedReads internal constructor(
    private val source: ChunkReads,
    private val leases: LeaseTable = Leases,
) {
    /** Who has the link's bytes. [Keeping] is [Free] with bytes held; a close while a read has its turn waits for it ([Ending]). */
    private enum class Turn { Free, Keeping, Reading, Ending, Closed }

    private val turn = AtomicReference(Turn.Free)

    private val stripe = leases.stripe()

    // Everything below belongs to whoever has the turn.
    private val held = HeldChunk(source)

    @Volatile
    private var ending: Ending = Ending.None

    /** The lease of the read whose block runs; stale otherwise. */
    private var open = Lent(0)
    private var frame: Any? = Unit
    private var frameEnd = 0
    private var heldEnd = 0

    /** Bytes the frame being received needs in one piece, as far as is known. */
    private var wanted = 1

    /** The bytes lent to the read that has the turn. */
    @PublishedApi internal val lent: Lent get() = open

    /** What the receive that has the turn decoded. */
    @PublishedApi internal val decoded: Any? get() = frame

    /** How the link's reads ended: once they did, every later read answers the same. */
    private sealed interface Ending {
        data object None : Ending

        class With(
            val end: End,
        ) : Ending
    }

    /** Takes the turn and at least [atLeast] bytes: this, with them [lent]; the [Failure] why not; or [isNotNow]. */
    @PublishedApi
    internal fun takeNow(atLeast: Int): Any {
        if (!start()) return LinkFailures.weClosed
        return within { look(atLeast) }
    }

    /** After [takeNow] answered [isNotNow]: the same, waiting as [policy] allows. Never [isNotNow]. */
    @PublishedApi
    internal suspend fun takeWaiting(
        policy: ReadPolicy,
        atLeast: Int,
    ): Any = waiting(policy, { it }) { look(atLeast) }

    /** The read's block is done: what it left unread is dropped. */
    @PublishedApi
    internal fun readDone() {
        leases.end(open.lease)
        held.drop()
        finish()
    }

    /** The read's block is done: what it left unread is the next read's. */
    @PublishedApi
    internal fun readKept() {
        leases.end(open.lease)
        held.dropIfRead()
        finish()
    }

    /** Takes the turn and one whole frame: this, with its value [decoded]; the [Failure] why not; or [isNotNow]. */
    @PublishedApi
    internal fun <D> frameNow(
        decoder: D,
        maxFrameBytes: Int,
    ): Any where D : Decoder<*>, D : FrameDetector {
        if (!start()) return LinkFailures.weClosed
        return within { lookForFrame(decoder, maxFrameBytes) }
    }

    /** After [frameNow] answered [isNotNow]: the same, waiting as [policy] allows. Never [isNotNow]. */
    @PublishedApi
    internal suspend fun <D> frameWaiting(
        decoder: D,
        maxFrameBytes: Int,
        policy: ReadPolicy,
    ): Any where D : Decoder<*>, D : FrameDetector = waiting(policy, ::truncated) { lookForFrame(decoder, maxFrameBytes) }

    /** The receive's block is done: the frame is dropped, and what came after it is the next read's. */
    @PublishedApi
    internal fun frameDone() {
        leases.end(open.lease)
        leaveFrame()
        finish()
    }

    @PublishedApi
    internal fun isNotNow(taken: Any): Boolean = taken === NotNow

    /** This side closed the link: reads from now answer it, and what is held goes back once no block uses it. */
    internal fun close() {
        while (true) {
            when (val now = turn.load()) {
                Turn.Free -> if (turn.compareAndSet(now, Turn.Closed)) return
                Turn.Reading -> if (turn.compareAndSet(now, Turn.Ending)) return
                Turn.Keeping ->
                    if (turn.compareAndSet(now, Turn.Ending)) {
                        held.drop()
                        turn.store(Turn.Closed)
                        return
                    }
                Turn.Ending, Turn.Closed -> return
            }
        }
    }

    /** What a send that threw [thrown] came to: a link its reads already saw lost is closed for that, not by us. */
    internal fun sendFailure(thrown: SocketException): Failure {
        val failure = thrown.asFailure(ourSide)
        val seen = ending
        return if (failure === LinkFailures.weClosed &&
            ourSide == OurSide.Open &&
            seen is Ending.With &&
            seen.end !== End.PeerFinished
        ) {
            seen.end
        } else {
            failure
        }
    }

    private val ourSide: OurSide
        get() =
            when (turn.load()) {
                Turn.Free, Turn.Keeping, Turn.Reading -> OurSide.Open
                Turn.Ending, Turn.Closed -> OurSide.Closed
            }

    /**
     * The link's owned read: bytes a scoped read kept come first, copied, then what [read] answers.
     *
     * @throws ReadInProgress while a scoped read, its block included, has the turn.
     */
    internal suspend inline fun owned(read: () -> ReadResult): ReadResult =
        when (val kept = kept()) {
            is Kept.Bytes -> kept.read
            Kept.None -> read()
        }

    internal sealed interface Kept {
        data object None : Kept

        class Bytes(
            val read: ReadResult,
        ) : Kept
    }

    internal fun kept(): Kept =
        when (turn.load()) {
            Turn.Reading -> throw ReadInProgress()
            Turn.Keeping -> if (start()) Kept.Bytes(copyKept()) else Kept.None
            Turn.Free, Turn.Ending, Turn.Closed -> Kept.None
        }

    private fun copyKept(): ReadResult =
        try {
            val own = BufferFactory.Default.allocate(held.remaining)
            own.write(held.bytes)
            own.resetForRead()
            ReadResult.Data(own)
        } finally {
            held.drop()
            finish()
        }

    /** Takes the turn: false once the link closed. */
    private fun start(): Boolean {
        while (true) {
            when (val now = turn.load()) {
                Turn.Free, Turn.Keeping -> if (turn.compareAndSet(now, Turn.Reading)) return true
                Turn.Reading -> throw ReadInProgress()
                // A close came while a read had the turn, and that read may be the caller itself.
                Turn.Ending, Turn.Closed -> return false
            }
        }
    }

    /** Gives the turn back. */
    private fun finish() {
        val after = if (held.remaining > 0) Turn.Keeping else Turn.Free
        if (turn.compareAndSet(Turn.Reading, after)) return
        // Closed meanwhile.
        held.drop()
        turn.store(Turn.Closed)
    }

    private fun look(atLeast: Int): Any {
        while (held.remaining < atLeast) {
            val got = more { it }
            if (got !== this) return got
        }
        open = Lent(leases.lend(held.bytes, stripe))
        return this
    }

    private fun <D> lookForFrame(
        decoder: D,
        maxFrameBytes: Int,
    ): Any where D : Decoder<*>, D : FrameDetector {
        while (true) {
            val size = frameSize(decoder, maxFrameBytes)
            if (size > maxFrameBytes) {
                held.drop()
                return settle(End.Overrun(Limit.MessageBytes, maxFrameBytes.toLong()))
            }
            if (size <= held.remaining) {
                decode(decoder, size)
                return this
            }
            wanted = size
            val got = more(::truncated)
            if (got !== this) return got
        }
    }

    /** Bytes the next frame needs in one piece, as far as [framing] can tell: more than [max] when it can never fit. */
    private fun frameSize(
        framing: FrameDetector,
        max: Int,
    ): Int {
        val remaining = held.remaining
        if (remaining == 0) return 1
        val peek =
            try {
                framing.peekFrameSize(HeldBytes(held.bytes))
            } catch (_: FrameTooLargeException) {
                return Int.MAX_VALUE
            }
        return when (peek) {
            is PeekResult.Complete -> if (peek.bytes > 0) peek.bytes else throw DecoderFindsNoFrames()
            PeekResult.NeedsMoreData -> if (remaining >= max) Int.MAX_VALUE else remaining + 1
            PeekResult.NoFraming -> throw DecoderFindsNoFrames()
        }
    }

    private fun decode(
        decoder: Decoder<*>,
        size: Int,
    ) {
        val bytes = held.bytes
        frameEnd = bytes.position() + size
        heldEnd = bytes.limit()
        bytes.setLimit(frameEnd)
        val lease = leases.lend(bytes, stripe)
        open = Lent(lease)
        try {
            frame = decoder.decode(LentView(lease, bytes), DecodeContext.Empty)
        } catch (thrown: Throwable) {
            leases.end(lease)
            leaveFrame()
            throw thrown
        }
    }

    /** Past the frame: its value is let go, and the bytes after it are there to read again. */
    private fun leaveFrame() {
        frame = Unit
        val bytes = held.bytes
        bytes.setLimit(heldEnd)
        bytes.position(frameEnd)
        held.dropIfRead()
    }

    /** The peer finished inside a frame. */
    private fun truncated(end: Failure): Failure =
        if (end === End.PeerFinished && held.remaining > 0) {
            End.Truncated(FrameKind.None, wanted.toLong(), held.remaining.toLong())
        } else {
            end
        }

    /** One look at the link: this once it gave bytes, what [missing] makes of why it never will, or [NotNow]. */
    private inline fun more(missing: (Failure) -> Failure): Any {
        when (val now = ending) {
            is Ending.With -> return missing(now.end)
            Ending.None -> Unit
        }
        return when (val got = source.now()) {
            is ReadBuffer -> this.also { held.add(got) }
            is SocketException -> missing(settle(got.asFailure(ourSide)))
            is Throwable -> throw got
            else -> got
        }
    }

    /** [failure], remembered when it is how the link's reads ended. */
    private fun settle(failure: Failure): Failure {
        if (failure is End) ending = Ending.With(failure)
        return failure
    }

    /** Runs [look] with the turn: it is kept while bytes are lent or the read must wait, and given back otherwise. */
    private inline fun within(look: () -> Any): Any {
        val got =
            try {
                look()
            } catch (thrown: Throwable) {
                finish()
                throw thrown
            }
        if (got is Failure) finish()
        return got
    }

    private suspend inline fun waiting(
        policy: ReadPolicy,
        missing: (Failure) -> Failure,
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
                        when (val read = source.next(left)) {
                            is ReadResult.Data -> this.also { held.add(read.buffer) }
                            ReadResult.End -> missing(settle(End.PeerFinished))
                            ReadResult.Reset -> missing(settle(LinkFailures.peerReset))
                        }
                    } catch (e: SocketException) {
                        missing(settle(e.asFailure(ourSide)))
                    }
                if (got === this) got = look()
            }
            got
        }
    }
}

/** [receive] was given a decoder whose `peekFrameSize` cannot tell where a frame ends in a stream. */
class DecoderFindsNoFrames internal constructor() : IllegalStateException()

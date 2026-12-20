@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.LaneWake
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * Where a tunnel's lane and its caller meet. The lane (the session's machine) hands bytes in with [deliver] and its end with
 * [readsEnded]; the caller's stream reads them from [inbound]. The caller's writes wait in [outbound] (a bounded queue, so a slow
 * peer holds a writer back) and the lane takes them in its flush, woken by [wake].
 *
 * One producer and one consumer on each queue, no lock: the queues are channels, the one shared word is [writeEnd].
 */
internal class TunnelPipe(
    private val memory: BufferFactory,
) {
    /** What the lane hands the reader. */
    sealed interface Inbound {
        class Piece(
            val bytes: ByteSegments,
        ) : Inbound

        class Over(
            val end: End,
        ) : Inbound
    }

    /** What the writer hands the lane. */
    sealed interface Outbound {
        class Piece(
            val bytes: ByteSegments,
        ) : Outbound

        object Finish : Outbound

        /** Nothing is waiting (or the queue is closed and empty). */
        object None : Outbound
    }

    /** Whether our direction is still writable. */
    private sealed interface WriteEnd {
        object Open : WriteEnd

        class Ended(
            val end: End,
        ) : WriteEnd
    }

    val inbound = Channel<Inbound>(Channel.UNLIMITED)
    val outbound =
        Channel<Outbound>(OUTBOUND_PIECES, onUndeliveredElement = { if (it is Outbound.Piece) it.bytes.close() })

    private val writeEnd = AtomicReference<WriteEnd>(WriteEnd.Open)
    private val laneWake = AtomicReference<LaneWake>(NoWake)

    /** The lane's wake, once its machine exists. */
    fun wakeWith(wake: LaneWake) {
        laneWake.store(wake)
    }

    fun wake() = laneWake.load().wake()

    // ── the lane's side ──────────────────────────────────────────────────────────────────────────────────────────

    /** Bytes of the tunnel arrived: held for the reader (a piece the reader never takes is closed when the stream ends). */
    fun deliver(piece: ByteSegments) {
        if (inbound.trySend(Inbound.Piece(piece)).isFailure) piece.close()
    }

    /**
     * The peer's direction ended with [end] ([End.PeerFinished] for a finish, anything else for a reset or a loss). A reset or a
     * loss ends our direction too; a finish does not (the tunnel is half-closed).
     */
    fun readsEnded(end: End) {
        if (end !== End.PeerFinished) endWrites(end)
        val unused = inbound.trySend(Inbound.Over(end))
        inbound.close()
    }

    /** Our direction cannot be written any more: [end] says why; writers waiting are woken with it. */
    fun endWrites(end: End) {
        writeEnd.compareAndSet(WriteEnd.Open, WriteEnd.Ended(end))
        outbound.close()
    }

    /** The next thing the writer handed over, or [Outbound.None]: the lane's flush takes them one at a time. */
    fun takeOutbound(): Outbound {
        val taken = outbound.tryReceive()
        return if (taken.isSuccess) taken.getOrThrow() else Outbound.None
    }

    /** Whether nothing further will ever be asked of the lane for this tunnel. */
    fun writesOpen(): Boolean = writeEnd.load() === WriteEnd.Open

    // ── the caller's side ────────────────────────────────────────────────────────────────────────────────────────

    /** The reads of the stream: what [inbound] holds, copied out of the connection's pieces as they are read (the piece's credit goes back then). */
    val reads: ScopedReads =
        ChunkedReads(
            object : ChunkReads {
                // The end the reads came to, once they did: every later read answers it again.
                private var over: End = NotOver

                override suspend fun next(deadline: Duration): Any {
                    if (over !== NotOver) return over
                    val taken =
                        if (deadline.isInfinite()) {
                            inbound.receiveCatching()
                        } else {
                            withTimeoutOrNull(deadline) { inbound.receiveCatching() } ?: return DeadlinePassed(0)
                        }
                    if (taken.isClosed) return LocalClose.also { over = it }
                    return when (val step = taken.getOrThrow()) {
                        is Inbound.Piece -> copyOut(step.bytes)
                        is Inbound.Over -> step.end.also { over = it }
                    }
                }
            },
            memory = memory,
        )

    /** The writes of the stream: each call's bytes are copied (the stream queues, so it copies) and handed to the lane. */
    val sends: ScopedSends = ScopedSends({ memory }) { bytes, _ -> write(bytes) }

    private suspend fun write(bytes: ReadBuffer): Outcome<Unit> {
        val now = writeEnd.load()
        if (now is WriteEnd.Ended) return Outcome.failed(now.end)
        val n = bytes.remaining()
        if (n == 0) return Outcome.Ok
        val copy = memory.allocate(n.bytes)
        copy.write(bytes)
        copy.resetForRead()
        val piece = Outbound.Piece(byteSegmentsOfRun(copy, FreedOnClose))
        try {
            outbound.send(piece)
        } catch (_: ClosedSendChannelException) {
            return Outcome.failed(endedWith())
        }
        wake()
        return Outcome.Ok
    }

    /** [SendStream.closeWrite]: our direction ends in order, after everything written. */
    suspend fun closeWrite(): Outcome<Unit> {
        val now = writeEnd.load()
        if (now is WriteEnd.Ended) return if (now.end === End.WeFinished) Outcome.Ok else Outcome.failed(now.end)
        if (!writeEnd.compareAndSet(WriteEnd.Open, WriteEnd.Ended(End.WeFinished))) return closeWrite()
        // The queue is still open for the lane to drain: the finish goes behind every piece written.
        try {
            outbound.send(Outbound.Finish)
        } catch (_: ClosedSendChannelException) {
            return Outcome.Ok
        }
        wake()
        outbound.close()
        return Outcome.Ok
    }

    private fun endedWith(): End =
        when (val now = writeEnd.load()) {
            is WriteEnd.Ended -> now.end
            WriteEnd.Open -> LocalClose
        }

    private fun copyOut(piece: ByteSegments): ReadBuffer {
        val copy =
            memory.allocate(
                piece.size.inWholeBytes
                    .toInt()
                    .coerceAtLeast(1)
                    .bytes,
            )
        piece.forEachRun { copy.write(it) }
        piece.close()
        copy.resetForRead()
        return copy
    }

    /** What is left unread or unsent is released: the stream is over. */
    fun release() {
        inbound.close()
        outbound.close()
        while (true) {
            val taken = inbound.tryReceive()
            if (!taken.isSuccess) break
            val step = taken.getOrThrow()
            if (step is Inbound.Piece) step.bytes.close()
        }
        while (true) {
            val taken = outbound.tryReceive()
            if (!taken.isSuccess) break
            val step = taken.getOrThrow()
            if (step is Outbound.Piece) step.bytes.close()
        }
    }

    private companion object {
        /** How many written pieces wait for the lane before a writer waits. */
        const val OUTBOUND_PIECES = 16
        val FreedOnClose = RunRelease { it.freeIfNeeded() }
        val LocalClose: End = End.WeClosed(EndCode.None)
        val NotOver: End = End.WeClosed(EndCode.None)
        val NoWake = LaneWake { }
    }
}

/** The stream of a tunnel: its reads and sends are the pipe's, its ends are the carrier's. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal open class PipeStream(
    private val pipe: TunnelPipe,
    private val ender: StreamEnder,
) : TunnelStream {
    override val readPolicy: Deadline = Deadline.UntilClosed
    override val writePolicy: Deadline = Deadline.UntilClosed

    @com.ditchoom.io.InternalIoApi
    override val scopedReads: ScopedReads get() = pipe.reads

    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ScopedSends get() = pipe.sends

    override suspend fun closeWrite(): Outcome<Unit> = pipe.closeWrite()

    override suspend fun close() {
        pipe.closeWrite().fold({ }, { })
        ender.closed()
    }

    override fun abort() = ender.aborted()
}

/** What a carrier does when its tunnel's stream is closed or aborted. */
internal interface StreamEnder {
    /** [TunnelStream.close] wrote our finish: the carrier ends the tunnel once the peer's end is read. */
    fun closed()

    /** [TunnelStream.abort]: both directions end at once. */
    fun aborted()
}

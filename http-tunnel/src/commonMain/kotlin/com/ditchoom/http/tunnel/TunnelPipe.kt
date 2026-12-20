@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LaneWake
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where a tunnel's lane and its caller meet. The lane (the session's machine) hands bytes in with [deliver] and its end with
 * [readsEnded]; the caller's stream reads them in place (the memory the connection received them in, lent for the block of a read,
 * `copy()` to keep) from [reads]. The caller's writes are lent to the lane as they are: a write hands the caller's own buffer to the
 * connection's framing and returns when the connection has let go of it, which is when the peer's flow-control window took it (HTTP/2,
 * RFC 9113 sections 5.2 and 6.9) and the link wrote it. So a writer never has more than one piece in flight, nothing is queued past
 * what the peer allows, and no byte is copied.
 *
 * One producer and one consumer on each side, no lock: the words they share are atomics, and no piece is wrapped or boxed.
 *
 * [piece] is the most bytes one handover carries: a protocol that frames (HTTP/2) names its default frame size, so a large write goes
 * out as frames that are views of the caller's buffer; HTTP/1.1 carries any size.
 */
internal class TunnelPipe(
    private val memory: BufferFactory,
    clock: Clock,
    private val piece: Int,
) {
    /** Whether our direction is still writable. */
    private sealed interface WriteEnd {
        object Open : WriteEnd

        class Ended(
            val end: End,
        ) : WriteEnd
    }

    private val inbox = PieceInbox()

    /** The one write in flight: the handle of the lent segments, or 0. */
    private val slot = AtomicLong(0L)

    /** The lent segments were let go of: the connection wrote them, or dropped them. */
    private val letGo = Signal()
    private val lent = RunRelease { letGo.raise() }

    private val writeEnd = AtomicReference<WriteEnd>(WriteEnd.Open)
    private val laneWake = AtomicReference<LaneWake>(NoWake)
    private val ender = AtomicReference<StreamEnder>(NoEnder)

    /** The lane's wake, once its machine exists. */
    fun wakeWith(wake: LaneWake) {
        laneWake.store(wake)
    }

    fun wake() = laneWake.load().wake()

    /** What a write that cannot be taken back does: the stream is reset, which makes the connection let go of what it holds. */
    fun endWith(stream: StreamEnder) {
        ender.store(stream)
    }

    // ── the lane's side ──────────────────────────────────────────────────────────────────────────────────────────

    /** Bytes of the tunnel arrived: held for the reader (a piece the reader never takes is closed when it leaves). */
    fun deliver(piece: ByteSegments) = inbox.deliver(piece)

    /**
     * The peer's direction ended with [end] ([End.PeerFinished] for a finish, anything else for a reset or a loss). A reset or a
     * loss ends our direction too; a finish does not (the tunnel is half-closed).
     */
    fun readsEnded(end: End) {
        if (end !== End.PeerFinished) endWrites(end)
        inbox.ended(end)
    }

    /** Our direction cannot be written any more: [end] says why; a writer waiting is woken with it. */
    fun endWrites(end: End) {
        writeEnd.compareAndSet(WriteEnd.Open, WriteEnd.Ended(end))
        val lent = slot.exchange(0L)
        if (lent != NONE) byteSegmentsOf(lent).close()
    }

    /**
     * The next thing the writer handed over: the handle of the lent segments, [FINISH] once our direction is finished in order (after
     * every piece written), or [NONE]. The lane takes what it can frame and offers the same again when it has no room.
     */
    fun takeOutbound(): Long {
        val lent = slot.exchange(0L)
        if (lent != NONE) return lent
        val now = writeEnd.load()
        return if (now is WriteEnd.Ended && now.end === End.WeFinished) FINISH else NONE
    }

    /** The stream's ends were told and its reader is not there: what is left unread is closed. */
    fun release() {
        inbox.leave()
        endWrites(LocalClose)
    }

    // ── the caller's side ────────────────────────────────────────────────────────────────────────────────────────

    /** The reads of the stream: the connection's pieces, lent in place, given back as they are read (the peer's credit goes back then). */
    val reads: ScopedReads = ChunkedReads(PieceSource(inbox), memory = memory, clock = clock)

    /** The writes of the stream: each call's bytes are lent to the lane as they are, and the call returns once the connection let go of them. */
    val sends: ScopedSends = ScopedSends({ memory }) { bytes, wait -> write(bytes, wait) }

    /** The reader leaves: what is unread is closed. */
    fun leave() = inbox.leave()

    /** Waits until the peer's direction is over, or [bound] has passed: whether it is. */
    suspend fun awaitReadsOver(bound: Duration): Boolean = inbox.awaitOver(bound)

    // One suspend function, so a write that waits keeps one continuation of its own: the lend, the wait and the loop share it.
    private suspend fun write(
        bytes: ReadBuffer,
        wait: Duration,
    ): Outcome<Unit> {
        while (bytes.hasRemaining()) {
            val now = writeEnd.load()
            if (now is WriteEnd.Ended) return Outcome.failed(now.end)
            val first = bytes.position()
            val last = bytes.limit()
            val n = minOf(last - first, piece)
            bytes.setLimit(first + n)
            // Lent as they are: the lane frames these very bytes, and lets go of them when the windows took them and the link wrote them.
            slot.store(handleOf(byteSegmentsOfRun(bytes, lent)))
            wake()
            var answer: Any = Unit
            val ended = writeEnd.load()
            if (ended is WriteEnd.Ended && takeBack()) {
                // Our direction ended while the bytes were being handed over: the lane never looked.
                answer = ended.end
            } else {
                try {
                    if (wait.isInfinite()) {
                        letGo.await()
                    } else if (withTimeoutOrNull(wait) { letGo.await() } == null) {
                        if (!takeBack()) cut()
                        answer = DeadlinePassed(0)
                    }
                } catch (cancelled: CancellationException) {
                    if (!takeBack()) cut()
                    throw cancelled
                }
                if (answer === Unit) {
                    val after = writeEnd.load()
                    if (after is WriteEnd.Ended && after.end !== End.WeFinished) answer = after.end
                }
            }
            bytes.setLimit(last)
            bytes.position(first + n)
            if (answer is Failure) return Outcome.failed(answer)
        }
        return Outcome.Ok
    }

    /** The lent bytes, if the lane never took them: closed here, and whether they were. */
    private fun takeBack(): Boolean {
        val back = slot.exchange(0L)
        if (back == NONE) return false
        byteSegmentsOf(back).close()
        letGo.take()
        return true
    }

    /**
     * The lane holds bytes of a write that gave up (cancelled, or past its bound), and the caller is about to use that memory again:
     * the stream is reset, which makes the connection let go, and the caller waits for that (a bounded moment) before it goes on.
     */
    private suspend fun cut() {
        ender.load().aborted()
        withContext(NonCancellable) { withTimeoutOrNull(CUT_WAIT) { letGo.await() } }
    }

    /** [SendStream.closeWrite]: our direction ends in order, after everything written. */
    suspend fun closeWrite(): Outcome<Unit> {
        val now = writeEnd.load()
        if (now is WriteEnd.Ended) return if (now.end === End.WeFinished) Outcome.Ok else Outcome.failed(now.end)
        if (!writeEnd.compareAndSet(WriteEnd.Open, WriteEnd.Ended(End.WeFinished))) return closeWrite()
        wake()
        return Outcome.Ok
    }

    companion object {
        /** No piece waits. */
        const val NONE = 0L

        /** The finish of our direction, in place of a piece's handle. */
        const val FINISH = -1L

        /** How long a write that gave up waits for the connection to let go of its bytes, once the stream was reset. */
        private val CUT_WAIT = 5.seconds

        private val LocalClose: End = End.WeClosed(com.ditchoom.outcome.EndCode.None)
        private val NoWake = LaneWake { }
        private val NoEnder: StreamEnder =
            object : StreamEnder {
                override fun closed() = Unit

                override fun aborted() = Unit
            }
    }
}

/**
 * The stream of a tunnel: its reads and sends are the pipe's, its ends are the carrier's. A graceful [close] says our finish and
 * returns; the goodbye then runs in [scope], bounded by [goodbye]: the peer's end ends it, and an end that does not come in time is
 * [StreamEnder.unanswered] (the stream is reset and its reads end typed). Whatever the reader left unread is closed then.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal open class PipeStream(
    private val pipe: TunnelPipe,
    private val ender: StreamEnder,
    private val scope: CoroutineScope,
    private val policy: Deadline,
) : TunnelStream {
    init {
        pipe.endWith(ender)
    }

    override val readPolicy: Deadline = Deadline.UntilClosed
    override val writePolicy: Deadline = policy

    @com.ditchoom.io.InternalIoApi
    override val scopedReads: ScopedReads get() = pipe.reads

    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ScopedSends get() = pipe.sends

    override suspend fun closeWrite(): Outcome<Unit> = pipe.closeWrite()

    override suspend fun close() {
        pipe.closeWrite().fold({ }, { })
        ender.closed()
        val bound = goodbyeLimit(policy)
        scope.launch {
            if (!pipe.awaitReadsOver(bound)) ender.unanswered()
            pipe.leave()
        }
    }

    override fun abort() {
        ender.aborted()
        pipe.leave()
    }
}

/**
 * How long the goodbye of a graceful close may take once everything written is on its way: the stream's write policy, at most
 * [GOODBYE_LIMIT], so a peer that never answers our finish never keeps a closed tunnel's memory or its stream. The same bound the
 * TCP connection's goodbye takes (its policy, at most five seconds).
 */
internal fun goodbyeLimit(policy: Deadline): Duration = minOf(policy.toDuration(), GOODBYE_LIMIT)

internal val GOODBYE_LIMIT = 5.seconds

/** What a carrier does when its tunnel's stream is closed or aborted. */
internal interface StreamEnder {
    /** [TunnelStream.close] wrote our finish: the carrier ends the tunnel once the peer's end is read. */
    fun closed()

    /** The peer did not end its direction within the goodbye: the carrier resets the tunnel and its reads end typed. */
    fun unanswered() = aborted()

    /** [TunnelStream.abort]: both directions end at once. */
    fun aborted()
}

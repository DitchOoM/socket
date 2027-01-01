@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)
@file:MustUseReturnValues

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.OneByOne
import com.ditchoom.io.OneByOneSends
import com.ditchoom.io.OutcomeWrites
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.afterSending
import com.ditchoom.io.chunk.CallBound
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.transferFailed
import com.ditchoom.io.within
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LaneWake
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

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
@InternalIoApi
class TunnelPipe(
    private val memory: BufferFactory,
    private val clock: Clock,
    private val piece: Int,
) {
    /** Whether our direction is still writable. */
    private sealed interface WriteEnd {
        object Open : WriteEnd

        /** Only in [endAtLetGo]: the lent piece was not let go of yet. */
        object StillLent : WriteEnd

        class Ended(
            val end: End,
        ) : WriteEnd
    }

    private val inbox = PieceInbox(clock)

    /** The one write in flight: the handle of the lent segments, or 0. */
    private val slot = AtomicLong(0L)

    /**
     * Raised once the lent segments were let go of (the connection wrote them, or dropped them). Every wait for that asks [endAtLetGo] whether they
     * were and only waits for the raise: a wait that gave up may have used up the raise in the moment it was ended, and one that found the piece out
     * may have left the raise for the next wait to find.
     *
     * A write that waits writes that loop out: a function of its own is one more continuation for each of them, and an inlined one a reference more
     * in the write's.
     */
    private val letGo = Signal()

    /**
     * Whether our direction was still open at the moment the lane let go of the lent piece. Every drop of a piece that did not go out
     * (a reset, a loss, a release) ends our direction first, so a piece let go of while it was open went out; the writer's answer is
     * decided here, not when it runs again, because a reset can arrive in between and must not turn a written piece into a failed write.
     */
    @kotlin.concurrent.Volatile
    private var endAtLetGo: WriteEnd = WriteEnd.Open
    private val lent =
        RunRelease {
            endAtLetGo = writeEnd.load()
            letGo.raise()
        }

    /**
     * Whether the writer has lent a piece that the lane has not let go of yet: the writer waits for the connection, not the connection for
     * the writer. It is [pieceLength] being not 0, so the pipe holds no field for it (a field of its own made the object 8 bytes larger in
     * each stream, and an atomic of its own 16 more).
     */
    fun isLentOut(): Boolean = pieceLength != 0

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
        writeEnd.compareAndSet(WriteEnd.Open, WriteEnd.Ended(end)).let { }
        letGoOfLent()
        halfOver()
    }

    /**
     * A half of the stream just ended (our direction, or the reader's leaving). When both are over the stream is over, however it ended
     * (finished, reset by either side, lost, cancelled), and the memory its sends kept for reuse goes back to the factory: this is the one
     * place, so no ending and no caller has to remember it. Whichever half ends last does it; [ScopedSends.close] is safe to call twice,
     * and a write after it only makes memory that is freed when it is given back.
     */
    private fun halfOver() {
        if (writeEnd.load() is WriteEnd.Ended && inbox.readerLeft()) sends.close()
    }

    /**
     * The next thing the writer handed over: the handle of the lent segments, [FINISH] once our direction is finished in order (after
     * every piece written), or [NONE]. The lane takes what it can frame, and gives segments it has no room for back with [noRoom]; a
     * finish it has no room for is answered again.
     */
    fun takeOutbound(): Long {
        val lent = slot.exchange(0L)
        if (lent != NONE) return lent
        val now = writeEnd.load()
        return if (now is WriteEnd.Ended && now.end === End.WeFinished) FINISH else NONE
    }

    /**
     * Nothing of [lent], which [takeOutbound] answered, was framed: it waits here for the next flush. The lane holds none of it, so a write
     * that gives up meanwhile takes it back, and the stream goes on.
     */
    fun noRoom(lent: Long) {
        slot.store(lent)
        // Our direction may have ended, or the writer given up, while the lane had it: nobody else lets go of it then.
        if (writeEnd.load() is WriteEnd.Ended || turn.load() === Turn.Leaving) letGoOfLent()
    }

    private fun letGoOfLent() {
        val lent = slot.exchange(NONE)
        if (lent != NONE) byteSegmentsOf(lent).close()
    }

    /** The stream's ends were told and its reader is not there: what is left unread is closed. */
    fun release() {
        leave()
        endWrites(LocalClose)
    }

    // ── the caller's side ────────────────────────────────────────────────────────────────────────────────────────

    /** The reads of the stream: the connection's pieces, lent in place, given back as they are read (the peer's credit goes back then). */
    private val source = PieceSource(inbox)
    private val chunked = ChunkedReads(source, memory = memory, clock = clock)
    val reads: ScopedReads get() = chunked

    /** [PieceSource.gap] of [reads]: none unless it is set. */
    var readGap: Duration by source::gap

    /** [PieceInbox.Peer.Over] once a read of [reads] returned the peer's end, which only happens after every piece before it was taken. */
    fun endRead(): PieceInbox.Peer = source.endRead()

    /**
     * The writes of the stream: each call's bytes are lent to the lane as they are, and the call returns once the connection let go of
     * them. A write that finds the pipe free and the lane taking at once makes no suspension ([TunnelSends.sendNow]); one that waits
     * suspends once, in [lentWrite].
     */
    private val tunnelSends = TunnelSends(this, OneByOneSends(OutcomeWrites(clock, InTurn())) { memory })
    val sends: ScopedSends get() = tunnelSends

    private inner class InTurn : OneByOne {
        override suspend fun take(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = write(bytes, deadline)

        override suspend fun takeAll(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = writeAll(buffers, deadline)
    }

    /** The reader leaves: what is unread is closed, and so is the piece a read stopped in (once no block has it). */
    fun leave() {
        inbox.leave()
        // The piece a read stopped in is the reads' own.
        chunked.leave()
        halfOver()
    }

    /** Waits until the peer's direction is over, or [bound] has passed: whether it is. */
    suspend fun awaitReadsOver(bound: Duration): Boolean = inbox.awaitOver(bound)

    // ── the writer's turn ────────────────────────────────────────────────────────────────────────────────────────

    /** Whose turn it is to have a piece in flight: one writer at a time, with no lock and no queue of waiters. */
    private sealed interface Turn {
        data object Free : Turn

        data object Held : Turn

        /** Held by a write of which a piece went and more is to come: one that leaves now leaves a part of a message out. */
        data object HeldPartOut : Turn

        /** Held by a write that gave up and waits for the lane to let go of its piece: one the lane gives back ([noRoom]) goes nowhere. */
        data object Leaving : Turn
    }

    private val turn = AtomicReference<Turn>(Turn.Free)

    /** A piece is in flight: what [writeNow] and [lend] answer when the lane has not let go of it yet. */
    private data object Lent

    /** Raised when a writer's turn ends: the one slow writer (the sends' lock lets one at a time wait) looks again. */
    private val turnOver = Signal()

    // The piece in flight: its first byte, its length, and the caller's limit, kept for the one writer that holds the turn.
    private var pieceFirst = 0

    @kotlin.concurrent.Volatile
    private var pieceLength = 0
    private var pieceLast = 0

    private fun claim(): Boolean = turn.compareAndSet(Turn.Free, Turn.Held)

    private fun giveTurn() {
        turn.store(Turn.Free)
        turnOver.raise()
    }

    private suspend fun claimed() {
        while (!claim()) turnOver.await()
    }

    /**
     * A write that takes the turn if it is free and the lane lets go of every piece at once: [Unit] when all of [bytes] went, the
     * failure why not, [NotNow] when the turn was taken (nothing was lent), or [Lent] when a piece is in flight and the lane has not let
     * go yet: [lentWrite] must then be called, and holds the turn until it returns.
     */
    fun writeNow(bytes: ReadBuffer): Any {
        if (!bytes.hasRemaining()) return Unit
        if (!claim()) return NotNow
        val answer = lendWhileLetGo(bytes)
        if (answer !== Lent) giveTurn()
        return answer
    }

    /** After [writeNow] answered [Lent]: waits for the piece in flight to be let go of, then lends the rest. */
    suspend fun lentWrite(bytes: ReadBuffer): Any {
        var answer: Any = Lent
        try {
            while (answer === Lent) {
                while (endAtLetGo === WriteEnd.StillLent) letGo.await()
                answer = pieceLetGo(bytes)
                if (answer === Unit) answer = lendWhileLetGo(bytes)
            }
        } catch (cancelled: CancellationException) {
            leaveMessage(bytes)
            throw cancelled
        } finally {
            giveTurn()
        }
        return answer
    }

    /** Lends [bytes] a piece at a time while the lane lets go of each at once: [Unit] when all went, a failure, or [Lent]. */
    private fun lendWhileLetGo(bytes: ReadBuffer): Any {
        while (bytes.hasRemaining()) {
            val lent = lend(bytes)
            if (lent !== Lent) return lent
            if (endAtLetGo === WriteEnd.StillLent) return Lent
            val answer = pieceLetGo(bytes)
            if (answer !== Unit) return answer
        }
        return Unit
    }

    /** Lends the next piece of [bytes] to the lane: [Lent], or the failure when our direction ended (nothing is lent then). */
    private fun lend(bytes: ReadBuffer): Any {
        val now = writeEnd.load()
        if (now is WriteEnd.Ended) return now.end
        pieceFirst = bytes.position()
        pieceLast = bytes.limit()
        pieceLength = minOf(pieceLast - pieceFirst, piece)
        bytes.setLimit(pieceFirst + pieceLength)
        endAtLetGo = WriteEnd.StillLent
        // Lent as they are: the lane frames these very bytes, and lets go of them when the windows took them and the link wrote them.
        slot.store(handleOf(byteSegmentsOfRun(bytes, lent)))
        wake()
        val ended = writeEnd.load()
        if (ended is WriteEnd.Ended && takeBack()) {
            // Our direction ended while the bytes were being handed over: the lane never looked.
            pieceKept(bytes)
            return ended.end
        }
        return Lent
    }

    /** The lane let go of the piece in flight: the caller's buffer is as it was, past the piece; [Unit], or the failure our direction ended with. */
    private fun pieceLetGo(bytes: ReadBuffer): Any {
        val after = endAtLetGo
        pieceDone(bytes)
        return if (after is WriteEnd.Ended && after.end !== End.WeFinished) after.end else Unit
    }

    private fun pieceDone(bytes: ReadBuffer) {
        bytes.setLimit(pieceLast)
        bytes.position(pieceFirst + pieceLength)
        if (bytes.hasRemaining()) turn.store(Turn.HeldPartOut)
        pieceLength = 0
    }

    /** The piece in flight was taken back before the lane looked: it is not sent, so the caller's buffer is as it was before the piece. */
    private fun pieceKept(bytes: ReadBuffer) {
        bytes.setLimit(pieceLast)
        bytes.position(pieceFirst)
        pieceLength = 0
    }

    // The slow path: a write the turn made wait, or one with a bound. The sends' lock lets one of these at a time wait for the turn.
    private suspend fun write(
        bytes: ReadBuffer,
        wait: Duration,
    ): Outcome<Unit, TransferFailed> {
        val bound = CallBound.of(wait, clock)
        if (!claimedWithin(wait)) return Outcome.failed(DeadlinePassed(0))
        try {
            return writeInTurn(bytes, bound)
        } finally {
            giveTurn()
        }
    }

    /** Several buffers, one message: the turn is held from its first piece to its last. */
    private suspend fun writeAll(
        buffers: List<ReadBuffer>,
        wait: Duration,
    ): Outcome<Unit, TransferFailed> {
        val bound = CallBound.of(wait, clock)
        if (!claimedWithin(wait)) return Outcome.failed(DeadlinePassed(0))
        try {
            var went = 0L
            for (bytes in buffers) {
                if (!bytes.hasRemaining()) continue
                val size = bytes.remaining()
                writeInTurn(bytes, bound).fold({ turn.store(Turn.HeldPartOut) }, { return Outcome.failed(it.afterSending(went)) })
                went += size
            }
            return Outcome.Ok
        } finally {
            giveTurn()
        }
    }

    /** Waits for the turn no longer than [wait]: whether it is ours. */
    private suspend fun claimedWithin(wait: Duration): Boolean {
        if (claim()) return true
        var held = false
        try {
            clock.within(wait, elapsed = { }) {
                claimed()
                held = true
            }
        } catch (cancelled: CancellationException) {
            if (held) giveTurn()
            throw cancelled
        }
        return held
    }

    private suspend fun writeInTurn(
        bytes: ReadBuffer,
        bound: CallBound,
    ): Outcome<Unit, TransferFailed> {
        val from = bytes.position()
        while (bytes.hasRemaining()) {
            var answer = lend(bytes)
            if (answer === Lent) {
                answer = Unit
                try {
                    val left = bound.left(clock)
                    if (left.isInfinite()) {
                        while (endAtLetGo === WriteEnd.StillLent) letGo.await()
                    } else {
                        clock.within(left, { }) { while (endAtLetGo === WriteEnd.StillLent) letGo.await() }
                        // The lane may have let go of the piece as the bound passed: it went, and only a piece still lent is late.
                        if (endAtLetGo === WriteEnd.StillLent) {
                            leaveMessage(bytes)
                            answer = DeadlinePassed((bytes.position() - from).toLong())
                        }
                    }
                } catch (cancelled: CancellationException) {
                    leaveMessage(bytes)
                    throw cancelled
                }
                if (answer === Unit) answer = pieceLetGo(bytes)
            }
            if (answer is Failure) return Outcome.failed(transferFailed(answer))
        }
        return Outcome.Ok
    }

    /**
     * The write in the turn gives up: nothing of it stays behind that a later write, or our finish, could follow as if it were whole. The
     * caller has its buffer back: before the piece in flight when that was taken back, behind it when the lane has it.
     */
    private suspend fun leaveMessage(bytes: ReadBuffer) {
        if (takeBack()) {
            pieceKept(bytes)
            if (turn.load() === Turn.Held) {
                // The lane may count this stream as one that waits for its peer.
                wake()
                return
            }
            ender.load().aborted()
        } else {
            cut(bytes)
            pieceDone(bytes)
        }
        endWrites(LocalClose)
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
     * the stream is reset, and the connection asked to let go of them. The caller goes on once it did, and not before: until then
     * they are read. That does not wait for the peer: what is owed of them goes out from a copy, and a piece the lane had no room for is
     * owed to nobody.
     */
    private suspend fun cut(bytes: ReadBuffer) {
        // Said before the slot is looked at, and the lane looks for it after it filled the slot: one of the two sees the other.
        turn.store(Turn.Leaving)
        letGoOfLent()
        val stream = ender.load()
        stream.aborted()
        stream.letGo(bytes)
        withContext(NonCancellable) { lentIsLetGoOf() }
    }

    /** Not inlined: Lincheck cannot follow a wait that is, in a lambda (LincheckInlinedWaitLincheckTest), and [cut] has its models. */
    private suspend fun lentIsLetGoOf() {
        while (endAtLetGo === WriteEnd.StillLent) letGo.await()
    }

    /** [SendStream.closeWrite][com.ditchoom.io.SendStream.closeWrite]: our direction ends in order, after everything written. */
    suspend fun closeWrite(): Outcome<Unit, TransferFailed> {
        val now = writeEnd.load()
        if (now is WriteEnd.Ended) return finishedAs(now)
        return tunnelSends.finishing {
            claimed()
            try {
                if (writeEnd.compareAndSet(WriteEnd.Open, WriteEnd.Ended(End.WeFinished))) {
                    wake()
                    halfOver()
                }
            } finally {
                giveTurn()
            }
            finishedAs(writeEnd.load() as WriteEnd.Ended)
        }
    }

    private fun finishedAs(over: WriteEnd.Ended): Outcome<Unit, TransferFailed> =
        if (over.end ===
            End.WeFinished
        ) {
            Outcome.Ok
        } else {
            Outcome.failed(over.end)
        }

    companion object {
        /** No piece waits. */
        const val NONE = 0L

        /** The finish of our direction, in place of a piece's handle. */
        const val FINISH = -1L

        private val LocalClose: End = End.WeClosed(com.ditchoom.outcome.EndCode.None)
        private val NoWake = LaneWake { }
        private val NoEnder: StreamEnder =
            object : StreamEnder {
                override fun closed() = Unit

                override fun aborted() = Unit

                override fun letGo(lent: ReadBuffer) = Unit
            }
    }
}

/** What a carrier does when its tunnel's stream is closed or aborted. */
@InternalIoApi
interface StreamEnder {
    /** `TunnelStream.close` wrote our finish: the carrier ends the tunnel once the peer's end is read. */
    fun closed()

    /** The peer did not end its direction within the goodbye: the carrier resets the tunnel and its reads end typed. */
    fun unanswered() = aborted()

    /** `TunnelStream.abort`: both directions end at once. */
    fun aborted()

    /** After [aborted]: the connection may still have a piece of [lent] on its way, and its owner wants it back ([com.ditchoom.io.LentRuns]). */
    fun letGo(lent: ReadBuffer)
}

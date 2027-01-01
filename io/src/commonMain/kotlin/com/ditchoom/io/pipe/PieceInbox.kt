@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.io.InternalIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.releaseSegmentsRun
import com.ditchoom.buffer.pool.segmentsRunBytes
import com.ditchoom.buffer.pool.segmentsRunSlice
import com.ditchoom.buffer.pool.segmentsRunTotal
import com.ditchoom.buffer.pool.segmentsRunWindow
import com.ditchoom.io.AtRest
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.KeptSlice
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.within
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Handle
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CreditedRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * What the lane hands the reader of a tunnel: the pieces of the peer's bytes, in order, and how the peer's direction ended. The lane
 * is the only producer ([deliver], [ended]); the reader's [PieceSource] is the only consumer. A piece is a `ByteSegments` handle, so
 * nothing is wrapped or boxed for it.
 *
 * When the reader leaves ([gone]) the pieces it never took are closed (their credit goes back to the peer) by whoever is there: the
 * leaving caller, or the lane when a piece arrives after.
 */
@InternalIoApi
class PieceInbox(
    /** The clock every wait here is bounded on: the link's own, so that a link in virtual time leaves no timer of real time behind. */
    internal val clock: Clock,
    /** Where a reader waits whose waits allocate nothing: [LookWait.None] for one that waits on [arrived]. Such a reader always [leave]s. */
    internal val looks: LookWait = LookWait.None,
) {
    /** Whether the peer's direction ended, and how. */
    sealed interface Peer {
        data object Open : Peer

        @Handle
        class Over(
            val end: End,
        ) : Peer
    }

    /** Who may take from the queue: one at a time, never waiting for each other. */
    private sealed interface Gate {
        data object Idle : Gate

        data object Taking : Gate
    }

    private sealed interface Reader {
        data object Here : Reader

        data object Left : Reader
    }

    private val queue = PieceQueue()
    private val peer = AtomicReference<Peer>(Peer.Open)
    private val gate = AtomicReference<Gate>(Gate.Idle)
    private val reader = AtomicReference<Reader>(Reader.Here)

    /** A piece, or the end, arrived: wakes a reader that waits. */
    val arrived = Signal()

    /** The peer's direction ended: completed once, wakes whoever waits for that. Made when somebody does. */
    private val over = AtomicReference<Told>(Told.Nobody)

    private sealed interface Told {
        data object Nobody : Told

        class Waiting(
            val said: CompletableDeferred<Unit>,
        ) : Told
    }

    fun peer(): Peer = peer.load()

    fun gone(): Boolean = reader.load() === Reader.Left

    // ── the lane's side ──────────────────────────────────────────────────────────────────────────────────────────

    /** Bytes of the tunnel arrived. A piece nobody will read is closed here. */
    fun deliver(piece: ByteSegments) {
        if (gone()) {
            piece.close()
            return
        }
        queue.push(handleOf(piece))
        arrived.raise()
        looks.wake()
        if (gone()) drain()
    }

    /** The peer's direction ended with [end]: the first end stays. */
    fun ended(end: End) {
        peer.compareAndSet(Peer.Open, Peer.Over(end)).let { }
        arrived.raise()
        looks.wake()
        val asked = over.load()
        if (asked is Told.Waiting) asked.said.complete(Unit)
    }

    // ── the reader's side ────────────────────────────────────────────────────────────────────────────────────────

    /** The oldest piece's handle, or [PieceQueue.NONE] when none waits (or somebody else is draining). */
    fun pop(): Long {
        if (!gate.compareAndSet(Gate.Idle, Gate.Taking)) return PieceQueue.NONE
        // Told before the queue is empty: whoever finds nothing here and then asks whose turn it is must not hear of the wait this piece ended.
        if (!queue.isEmptyNow()) turns.took()
        val handle = queue.pop()
        gate.store(Gate.Idle)
        // The gate is given back and then the reader looked at; [leave] says that it left and then tries the gate: one of the two drains.
        if (gone()) drain()
        return handle
    }

    /** Whether a piece waits to be taken, as of now: from any thread. */
    fun holdsPieces(): Boolean = !queue.isEmptyNow()

    /** Told whose turn it is, the reader's or the peer's. Set before the first piece, while nobody reads. */
    @kotlin.concurrent.Volatile
    var turns: ReadTurns = ReadTurns.Untold

    /** Waits until the peer's direction is over, or [bound] has passed: whether it is over. */
    suspend fun awaitOver(bound: Duration): Boolean {
        if (peer.load() is Peer.Over) return true
        val asked = Told.Waiting(CompletableDeferred())
        val said = if (over.compareAndSet(Told.Nobody, asked)) asked else over.load() as Told.Waiting
        // It may have ended before it could be told that somebody waits.
        if (peer.load() is Peer.Over) return true
        clock.within(bound, elapsed = { }) { said.said.await() }
        return peer.load() is Peer.Over
    }

    /** Whether the reader left ([leave]). */
    internal fun readerLeft(): Boolean = reader.load() === Reader.Left

    /** The reader will not read again: what it never took is closed. */
    fun leave() {
        reader.store(Reader.Left)
        if (looks !== LookWait.None) {
            looks.leave()
            looks.wake()
        }
        drain()
    }

    /** Whether a look would find something new: a piece, the peer's end, or that the reader left. */
    internal fun hasNews(): Boolean = !queue.isEmptyNow() || peer.load() is Peer.Over || gone()

    /**
     * Open again for another direction's pieces. Only once the lane said this one's end, which is the last it says, and the reader left with
     * nothing in the queue. A take looks at its reader after it gave the gate back, so none may be under way: [rest] says so.
     */
    @Suppress("UNUSED_PARAMETER")
    fun renew(rest: AtRest) {
        over.store(Told.Nobody)
        peer.store(Peer.Open)
        reader.store(Reader.Here)
    }

    private fun drain() {
        while (true) {
            if (!gate.compareAndSet(Gate.Idle, Gate.Taking)) return
            while (true) {
                val handle = queue.pop()
                if (handle == PieceQueue.NONE) break
                byteSegmentsOf(handle).close()
            }
            gate.store(Gate.Idle)
            // A piece pushed, or a leave, while the gate was held found it taken and went: whoever gives the gate back looks again, here and in [pop].
            if (queue.isEmptyNow()) return
        }
    }
}

/**
 * The reads of a tunnel's stream: the pieces of its [inbox], each run of each lent in place (the memory the connection received it
 * in), and given back run by run as the reader reads past it, which is when the peer's flow-control credit goes back (or, for a run the
 * reader keeps with `retain()`, when it is kept: see [handOver]). Only a read that spans two pieces copies, as every scoped read does.
 */
@InternalIoApi
class PieceSource(
    private val inbox: PieceInbox,
) : ChunkReads {
    /**
     * How long a read waits at most for the next piece, whatever its own policy says; every piece begins it anew. Set by whoever gives the reads to
     * their reader, before or between reads.
     */
    @kotlin.concurrent.Volatile
    var gap: Duration = Duration.INFINITE

    // What a read has seen of the peer's end: the end itself once a read returned it, every piece before it having been taken.
    private val endRead = AtomicReference<PieceInbox.Peer>(PieceInbox.Peer.Open)

    /** [PieceInbox.Peer.Over] once a read returned the peer's end (so the reader has read to the end of its direction), else [PieceInbox.Peer.Open]. */
    fun endRead(): PieceInbox.Peer = endRead.load()

    // The piece being served, run by run.
    private var handle = 0L
    private var run = 0
    private var runs = 0

    // The runs lent and not yet given back, oldest first.
    private val lentViews = Array<ReadBuffer>(LENT) { ReadBuffer.EMPTY_BUFFER }
    private val lentHandles = LongArray(LENT)
    private val lentRuns = IntArray(LENT)
    private var lentFirst = 0
    private var lentCount = 0

    override fun now(): Any = take()

    override suspend fun next(deadline: Duration): Any {
        val within = if (gap < deadline) gap else deadline
        if (inbox.looks === LookWait.None || !within.isInfinite()) return nextWaited(within)
        val peer = inbox.peer()
        val got = take()
        if (got !== NotNow) return got
        if (peer is PieceInbox.Peer.Over) {
            endRead.store(peer)
            return peer.end
        }
        if (inbox.gone()) return Closed
        inbox.turns.waits()
        return inbox.looks.await(inbox)
    }

    private suspend fun nextWaited(deadline: Duration): Any {
        while (true) {
            // The end is read before the queue: a piece pushed before it is there to take.
            val peer = inbox.peer()
            val got = take()
            if (got !== NotNow) return got
            if (peer is PieceInbox.Peer.Over) {
                endRead.store(peer)
                return peer.end
            }
            if (inbox.gone()) return Closed
            inbox.turns.waits()
            try {
                if (deadline.isInfinite()) {
                    inbox.arrived.await()
                } else if (!inbox.clock.within(deadline, { false }) { inbox.arrived.await().let { true } }) {
                    inbox.turns.gaveUp()
                    return DeadlinePassed(0)
                }
            } catch (e: CancellationException) {
                inbox.turns.gaveUp()
                throw e
            }
        }
    }

    override fun giveBack(bytes: ReadBuffer) {
        var i = 0
        while (i < lentCount) {
            val at = (lentFirst + i) % LENT
            if (lentViews[at] === bytes) {
                releaseSegmentsRun(lentHandles[at], lentRuns[at])
                lentViews[at] = ReadBuffer.EMPTY_BUFFER
                // Given back in order: the oldest leaves the ring.
                if (i == 0) {
                    lentFirst = (lentFirst + 1) % LENT
                    lentCount--
                    compact()
                }
                return
            }
            i++
        }
    }

    // Runs given back out of order leave holes at the front of the ring: skipped once they are first.
    private fun compact() {
        while (lentCount > 0 && lentViews[lentFirst] === ReadBuffer.EMPTY_BUFFER) {
            lentFirst = (lentFirst + 1) % LENT
            lentCount--
        }
    }

    /**
     * A reader that keeps [bytes] past its block gets the piece's own memory, not a copy, and the peer's credit for it goes back now:
     * a body kept whole must not hold shut the window it is still arriving through (RFC 9113 section 5.2). The run stays pinned, in a
     * slice of its own, until the segments are closed; the piece's [CreditedRun] pays its credit once, here, and its release later pays
     * nothing. A piece that cannot pay early (no credit to pay, or memory not from a counted slice) is not handed over, nor is one of a
     * connection of whose read buffers readers keep so many already that it might have none left to read on: the reader copies it.
     */
    override fun handOver(bytes: ReadBuffer): ByteSegments? {
        if (bytes !is CreditedRun) return null
        val at = lentAt(bytes)
        if (at < 0) return null
        val unread = bytes.remaining()
        if (unread == 0 || (bytes is KeptSlice && !bytes.mayBeKept())) return null
        val handle = lentHandles[at]
        val index = lentRuns[at]
        val consumed = segmentsRunBytes(handle, index) - unread
        val kept = byteSegmentsOfChunk(segmentsRunSlice(handle, index, consumed, unread))
        bytes.payCreditNow()
        giveBack(bytes)
        return kept
    }

    /** For another direction's pieces: everything lent was given back and the inbox is [PieceInbox.renew]ed. */
    @Suppress("UNUSED_PARAMETER")
    fun renew(rest: AtRest) = endRead.store(PieceInbox.Peer.Open)

    private fun lentAt(bytes: ReadBuffer): Int {
        var i = 0
        while (i < lentCount) {
            val at = (lentFirst + i) % LENT
            if (lentViews[at] === bytes) return at
            i++
        }
        return -1
    }

    private fun take(): Any {
        while (true) {
            if (inbox.gone()) {
                leaveCursor()
                return NotNow
            }
            if (handle == 0L) {
                val next = inbox.pop()
                if (next == PieceQueue.NONE) return NotNow
                handle = next
                run = 0
                runs = segmentsRunTotal(next)
                if (runs == 0) {
                    byteSegmentsOf(next).close()
                    handle = 0L
                    continue
                }
            }
            val view = segmentsRunWindow(handle, run, 0)
            if (lentCount == LENT) return NotNow // more runs held than the reads ever hold: not reachable, and never lost
            val at = (lentFirst + lentCount) % LENT
            lentViews[at] = view
            lentHandles[at] = handle
            lentRuns[at] = run
            lentCount++
            if (++run == runs) handle = 0L
            if (view.hasRemaining()) return view
            giveBack(view)
        }
    }

    /** The runs of the piece in hand that no read came to. */
    override fun left() = leaveCursor()

    // The reader is gone: the rest of the piece in hand is closed with the handle.
    private fun leaveCursor() {
        if (handle != 0L) {
            byteSegmentsOf(handle).close()
            handle = 0L
        }
    }

    private companion object {
        const val LENT = 4
        val Closed: End = End.WeClosed(EndCode.None)
    }
}

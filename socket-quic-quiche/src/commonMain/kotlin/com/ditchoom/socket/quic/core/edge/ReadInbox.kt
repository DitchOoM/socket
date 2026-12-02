@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.Inside
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.Landed
import com.ditchoom.socket.quic.core.observe.OpPlace
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.InHand
import com.ditchoom.socket.quic.core.stream.Retry
import com.ditchoom.socket.quic.core.stream.Side
import com.ditchoom.socket.quic.core.stream.StreamTable
import com.ditchoom.socket.quic.core.stream.Streams
import com.ditchoom.socket.quic.core.stream.Waiter
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * The suspend reads of a stream, on the receiver's mechanism: a parked read takes a receiver's place. The loop reads what
 * quiche holds into the stream's one buffer ([ReadLend]) and lends it to the read, whose block runs on it; the loop
 * reads nothing while no read is parked, so the stream's flow-control window stays shut until the next read. A read
 * allocates no buffer, and the loop allocates nothing to answer it.
 *
 * What a keeping read's block left stays in the buffer, and the loop reads after it: the next read is lent the kept
 * bytes and what arrived since as one piece, once it has as many as it needs. The stream's end is answered once
 * nothing is kept, and until then this stays the stream's parked reader, so the connection's end finds what it keeps.
 */
@Queue
internal class ReadInbox(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
) : ConnWork(),
    Waiter,
    Bounded {
    private val buffer = ReadLend(connection, stream, this)

    /** Whether this is queued to run inside already: a work is queued once at a time. */
    private val scheduled = AtomicInt(0)

    /** Inside only: the deadline of the read [leaseFor] that parked, and the stream's end. */
    private var lease: Lease = Lease.None
    private var leaseFor: ReadHold = ReadHold.Idle
    private var end: ReadEnd = ReadEnd.Open

    // ---- the caller ----

    /**
     * Parks until the stream has [need] bytes in one piece, its end, or [bound]; after the connection's end, what it
     * held for the stream.
     */
    suspend fun next(
        bound: Duration,
        place: CallerPlace,
        need: Int,
        unread: Unread,
    ): ReadNext = buffer.next(bound, place, need, unread)

    /** The read's block is done with [bytes], which [next] answered: see [ReadLend.done]. */
    fun done(
        bytes: ReadBuffer,
        unread: Unread,
    ) = buffer.done(bytes, unread)

    /** The stream reads no more (a stop): a parked read meets the close, and the buffer goes back. */
    fun letGo() = buffer.letGo()

    /** A receiver takes the stream, unless a read's block has its bytes: see [ReadLend.passOn]. */
    fun passOn(): Pass = buffer.passOn()

    /** The receiver [passOn] was for never came to be. */
    fun unpass() = buffer.unpass()

    /** Inside: the receiver that took the stream copies what is kept into [into], and the buffer goes back. */
    fun passTo(into: PlatformBuffer): Int {
        letLeaseGo()
        return buffer.passTo(into)
    }

    /** The receiver that took the stream ended before it took what is kept: the buffer goes back. */
    fun dropPassed() = buffer.dropPassed()

    /** Inside: the stream's end as the reads met it, for the receiver that took the stream. */
    fun endMet(): ReadEnd = end

    /** Never handed to the connection: another read made the stream's inbox first. */
    fun discard() = buffer.discard()

    override fun inHand(): InHand = buffer.inHand()

    fun schedule(place: CallerPlace) {
        scheduled(place)
    }

    /** [schedule], saying where this went: queued already when it was. */
    fun scheduled(place: CallerPlace): OpPlace = if (scheduled.compareAndSet(0, 1)) connection.placed(this, place) else OpPlace.Queued

    // ---- inside ----

    override fun run(inside: Inside) {
        scheduled.store(0)
        guarded(::failed) {
            when (val state = inside.streams.state) {
                is Streams.Ended -> return connectionEnded(state.end)
                is Streams.Live -> Unit
            }
            when (val now = buffer.now()) {
                is ReadHold.Leaving -> return leave(inside.streams)
                is ReadHold.Waiting -> Unit
                is ReadHold.Idle -> {
                    // No read waits: the deadline of one that did is let go, and a stream that ended with nothing kept settles.
                    if (leaseFor !== now) letLeaseGo()
                    if (settledOr() == Retry.Settled) inside.streams.unpark(stream, this)
                    return
                }
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.Passing, is ReadHold.LeavingLent,
                is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
                -> {
                    if (leaseFor !== now) letLeaseGo()
                    return
                }
            }
            when (end) {
                is ReadEnd.Open -> if (inside.streams.isSpent(stream)) ended(ScopedRead.End.PeerFinished)
                is ReadEnd.Ended -> Unit
            }
            when (val now = end) {
                is ReadEnd.Ended ->
                    if (buffer.keptFrom() == buffer.keptUntil()) {
                        if (answered(now.answer) == Retry.Settled) inside.streams.unpark(stream, this)
                        return
                    }
                is ReadEnd.Open -> Unit
            }
            val entry = inside.streams.entry(stream)
            when (drain(inside.streams)) {
                Retry.Again -> {
                    entry.parkReader(this)
                    when (val now = buffer.now()) {
                        is ReadHold.Waiting -> if (leaseFor !== now) arm(now, inside)
                        is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.Passing,
                        is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
                        -> Unit
                    }
                }
                // A read parked on an earlier run is still the entry's reader: it leaves, so the spent entry goes.
                Retry.Settled -> inside.streams.unpark(stream, this)
            }
        }
    }

    override fun retry(table: StreamTable): Retry {
        var answer = Retry.Settled
        guarded(::failed) {
            answer =
                when (buffer.now()) {
                    is ReadHold.Leaving -> {
                        letLeaseGo()
                        buffer.leave()
                        Retry.Settled
                    }
                    is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent -> Retry.Settled
                    // The receiver that took the stream parks in this one's place once it took what is kept.
                    is ReadHold.Passing -> Retry.Again
                    is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
                    is ReadHold.LeavingLent,
                    -> drain(table)
                }
        }
        return answer
    }

    /**
     * Answers a parked read with what the buffer keeps and what quiche holds for the stream after it, once they are
     * as many as the read needs, or with the stream's end. With no read parked nothing is read; what was read for a
     * read that still waits for more, or that was cancelled as it landed, is kept for the next.
     */
    private fun drain(table: StreamTable): Retry {
        val waiting =
            when (val now = buffer.now()) {
                is ReadHold.Waiting -> now
                is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.Passing,
                is ReadHold.LeavingLent, is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
                -> return settledOr()
            }
        if (buffer.keptFrom() == buffer.keptUntil()) {
            buffer.holds(0, 0)
        } else if (buffer.keptFrom() + waiting.need > ReadLend.LENT_ROOM || ReadLend.LENT_ROOM - buffer.keptUntil() < ReadLend.LENT_ROOM / 4) {
            if (buffer.keptFrom() > 0) buffer.compact()
        }
        val from = buffer.keptFrom()
        var until = buffer.keptUntil()
        while (until < ReadLend.LENT_ROOM && end is ReadEnd.Open) {
            val read =
                table.io.recv(stream, buffer.address + until, ReadLend.LENT_ROOM - until).fold(
                    more = { it },
                    last = { read ->
                        table.entry(stream).finished()
                        ended(ScopedRead.End.PeerFinished)
                        read
                    },
                    nothingYet = { 0 },
                    gone = {
                        ended(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released)))
                        0
                    },
                    reset = { code ->
                        table.entry(stream).receiveEnded(Side.Reset(code))
                        ended(ScopedRead.End.PeerReset(code))
                        0
                    },
                    error = { code ->
                        end = ReadEnd.Ended(ReadNext.Refused(Raised.ReadRefused(stream, code)))
                        0
                    },
                )
            until += read
            if (read == 0) break
        }
        buffer.holds(from, until)
        val length = until - from
        val met = end
        if (length < waiting.need) {
            return when (met) {
                // A full buffer cannot happen here: a read needs no more than the buffer's room.
                is ReadEnd.Open -> Retry.Again
                is ReadEnd.Ended -> if (length == 0) answered(met.answer) else unmet(met)
            }
        }
        letLeaseGo()
        return when (buffer.lend(waiting, from, until, lentAs(waiting, met))) {
            Landed.First -> settledOr()
            // Its read was cancelled as they landed: the bytes are kept for the next read, the end after them.
            Landed.Late -> Retry.Again
        }
    }

    /** Whose the buffer is while [waiting]'s block has it: a keeping read at the stream's end hands it back to the loop. */
    private fun lentAs(
        waiting: ReadHold.Waiting,
        met: ReadEnd,
    ): ReadHold =
        when (met) {
            is ReadEnd.Open -> ReadHold.Lent
            is ReadEnd.Ended ->
                when (waiting.unread) {
                    Unread.Kept -> ReadHold.LentLast
                    Unread.Dropped -> ReadHold.Lent
                }
        }

    /** Answers the parked read that the stream gives no more than it keeps, which is fewer than the read needs. */
    private fun unmet(met: ReadEnd.Ended): Retry {
        letLeaseGo()
        buffer.answer(met.unmet)
        return Retry.Again
    }

    /** Answers the parked read with [next], no bytes lent. */
    private fun answered(next: ReadNext): Retry {
        letLeaseGo()
        buffer.answer(next)
        return settledOr()
    }

    private fun ended(why: ScopedRead.End) {
        end =
            when (why) {
                is ScopedRead.End.PeerFinished -> FINISHED
                is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded -> ReadEnd.Ended(ReadNext.Ended(why))
            }
    }

    /** Settled once the stream ended and nothing of it is kept; its buffer goes back then, or when the block that has it returns. */
    private fun settledOr(): Retry =
        when (val now = end) {
            is ReadEnd.Open -> Retry.Again
            is ReadEnd.Ended -> buffer.spent(now)
        }

    private fun arm(
        waiting: ReadHold.Waiting,
        inside: Inside,
    ) {
        letLeaseGo()
        leaseFor = waiting
        lease = connection.deadlines.arm(this, waiting.bound, inside)
        connection.ops.parked(waiting.mark, stream.id, waiting.bound)
    }

    private fun letLeaseGo() {
        lease = connection.deadlines.disarm(lease)
        leaseFor = ReadHold.Idle
    }

    /** Inside: the bound of the read that parked passed while it still waited. */
    fun expired(inside: Inside) {
        val now = buffer.now()
        if (now !== leaseFor) return
        letLeaseGo()
        buffer.answer(ReadNext.DeadlinePassed)
    }

    /** The stream let this go: the buffer goes back, and the stream's slot no longer waits on it. */
    private fun leave(table: StreamTable) {
        letLeaseGo()
        buffer.leave()
        table.unpark(stream, this)
    }

    private fun failed(failure: Exception) {
        end = ReadEnd.Ended(ReadNext.Refused(Raised.Thrown(failure)))
        answered(ReadNext.Refused(Raised.Thrown(failure)))
    }

    /** The connection ended: a parked read takes what the end held; the buffer goes back once no block has it. */
    override fun connectionEnded(end: ConnEnd) {
        letLeaseGo()
        buffer.connectionEnded()
    }

    override fun gone(end: ConnEnd) {
        scheduled.store(0)
        connectionEnded(end)
    }

    private companion object {
        /** The end most streams meet, made once. */
        val FINISHED = ReadEnd.Ended(ReadNext.Ended(ScopedRead.End.PeerFinished))
    }
}

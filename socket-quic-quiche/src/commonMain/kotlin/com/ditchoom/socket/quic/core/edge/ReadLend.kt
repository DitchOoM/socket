package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.observe.Landed
import com.ditchoom.socket.quic.core.observe.OpId
import com.ditchoom.socket.quic.core.observe.OpKind
import com.ditchoom.socket.quic.core.observe.OpPlace
import com.ditchoom.socket.quic.core.observe.Queue
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * A stream's read buffer ([bytes]) and who has it ([ReadHoldCell]): the loop lends it to a read, a block returns it,
 * and the connection's end keeps what it holds for the next read. Any thread; a move that needs the loop schedules
 * [inbox].
 */
@Queue
internal class ReadLend(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
    private val inbox: ReadInbox,
) : ReadHoldCell(),
    MemoryHolder {
    val bytes = LentBytes(connection.pool)

    /** The stream's reader only: the buffer whose frame a receive's block has, or [NotFramed]. */
    private var framed: Any = NotFramed

    /** The read [id] parks, claiming its submit's record first, so the stages the loop records come after it. */
    suspend fun parked(
        bound: Duration,
        place: CallerPlace,
        id: OpId,
        want: ReadWant,
    ): ReadNext =
        suspendCancellableCoroutine { caller ->
            connection.ops.submitted(id.of(OpKind.ScopedRead), stream.id) {
                if (moved(ReadHold.Idle, ReadHold.Waiting(caller, bound, id, want))) {
                    inbox.scheduled(place)
                } else {
                    // The buffer is not the loop's to lend: the read is answered without waiting.
                    OpPlace.Refused.also { caller.resume(notIdle(want.need)) { _, answer, _ -> answer.freeUntaken() } }
                }
            }
        }

    /**
     * The read's block is done with [lent]. What it left of the stream's own buffer is kept or dropped as [unread]
     * says, the buffer is fitted to the next read's [need] (at most [bound], see [LentBytes.fit]), and it is the loop's
     * again, or goes back; bytes the connection's end held go back to it.
     */
    fun done(
        lent: ReadBuffer,
        unread: Unread,
        need: Int,
        bound: Int,
    ) {
        if (bytes.isOwn(lent)) {
            bytes.left(unread)
            bytes.fit(need, bound)
            return returned()
        }
        connection.edge.heldDone(stream, lent, unread)
    }

    /** Whether the connection's sweep visits this while the buffer is held. */
    private var watching = Watching.No

    /** Inside: the connection's sweep visits this from now, once, until it finds the buffer gone. */
    fun watched() {
        if (watching == Watching.No) {
            watching = Watching.Yes
            connection.pool.watch(this)
        }
    }

    /**
     * The sweep, inside: a buffer nobody has, with nothing kept and no byte arrived since the last visit, goes back; one
     * a read's block or a receiver has, or that keeps bytes, stays.
     */
    override fun visit(): IdleVisit {
        val fresh = bytes.usedSince()
        val visit =
            when (now()) {
                is ReadHold.Idle, is ReadHold.Waiting ->
                    if (!bytes.isHeld()) {
                        IdleVisit.Empty
                    } else if (fresh == Arrival.Came || bytes.keeps()) {
                        IdleVisit.Holding
                    } else {
                        bytes.giveBack()
                        IdleVisit.Empty
                    }
                // Its buffer went back already.
                is ReadHold.Left, is ReadHold.Spent -> IdleVisit.Empty
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept, is ReadHold.Passing,
                is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.SpentLent,
                -> IdleVisit.Holding
            }
        if (visit == IdleVisit.Empty) watching = Watching.No
        return visit
    }

    /** A receive's block has the frame in [bytes] until [frameDone]. */
    fun holdsFrame(bytes: ReadBuffer) {
        framed = bytes
    }

    /** A receive's block is done with its frame: the stream keeps the bytes after it. Nothing when no block has one. */
    fun frameDone() {
        val now = framed
        if (now is ReadBuffer) {
            framed = NotFramed
            done(now, Unread.Kept, 0, LentBytes.ROOM)
        }
    }

    /** Never handed to the connection: another read made the stream's inbox first. */
    fun discard() = bytes.giveBack()

    /** Lends [waiting] the bytes [from] until [until], held as [how] says; [Landed.Late] when it was cancelled first. */
    fun lend(
        waiting: ReadHold.Waiting,
        from: Int,
        until: Int,
        how: ReadHold,
    ): Landed {
        bytes.shows(from, until)
        // Without a cancellation handler on the wait, this resume allocates nothing.
        return wake(waiting, how, bytes.answer) { connection.edge.handed.add(stream, inbox) }
    }

    /** The receiver that took the stream copies what is kept into [into], and the buffer goes back. */
    fun passTo(into: PlatformBuffer): Int {
        if (!moved(ReadHold.Passing, ReadHold.Left)) return 0
        return bytes.copyKeptTo(into).also { bytes.giveBack() }
    }

    override fun keptCount(): Int = bytes.until - bytes.from

    override fun showsKept(): ReadNext {
        bytes.shows(bytes.from, bytes.until)
        return bytes.answer
    }

    override fun giveBack() = bytes.giveBack()

    override fun keptAtEnd() = connection.edge.keeps(stream, this)

    override fun readReturned() = connection.edge.returned(stream)

    override fun toLoop() = inbox.schedule(CallerPlace.HandToLoop)

    override fun afterEnd(need: Int): ReadNext = connection.afterEnd(stream, need)

    override fun unmetAfterEnd(): ReadNext = connection.unmetAfterEnd()

    override fun woken(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
    ): Landed = wake(waiting, to, next)

    override fun wokenAtEnd(waiting: ReadHold.Waiting): Landed =
        connection.ops.woken(waiting.mark, stream.id) {
            if (ended(waiting) == AtEnd.Moved) {
                Landed.Late
            } else {
                waiting.caller.resume(notIdle(waiting.want.need)) { _, answer, _ -> answer.freeUntaken() }
                Landed.First
            }
        }

    /** Moves [waiting] to [to] and resumes it with [next], after [ahead]; [Landed.Late] when it moved first. */
    private inline fun wake(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
        ahead: () -> Unit = {},
    ): Landed =
        connection.ops.woken(waiting.mark, stream.id) {
            if (moved(waiting, to)) {
                ahead()
                waiting.caller.resume(next)
                Landed.First
            } else {
                Landed.Late
            }
        }
}

/** No receive's block has a frame. */
private object NotFramed

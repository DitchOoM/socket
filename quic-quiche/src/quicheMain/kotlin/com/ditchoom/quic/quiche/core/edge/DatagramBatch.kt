package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.DatagramRefusal
import com.ditchoom.quic.quiche.QuicDatagramRefused
import com.ditchoom.quic.quiche.core.conn.BatchLease
import com.ditchoom.quic.quiche.core.conn.BatchReader
import com.ditchoom.quic.quiche.core.conn.BatchWaiter
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Datagrams
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.LentAtEnd
import com.ditchoom.quic.quiche.core.conn.Receipt
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.outsideTheBatch
import kotlin.time.Duration

/** What a batch receive came to; what it took is in its [LentBatch]. */
internal sealed interface BatchAnswer : HandAnswer {
    data object Taken : BatchAnswer

    class Ended(
        val end: ConnEnd,
    ) : BatchAnswer

    class Failed(
        val failure: OpFailure,
        val during: QuicCloseCircumstance,
    ) : BatchAnswer

    data object Cancelled : BatchAnswer

    /** The datagram flow was closed by its owner while the receive was parked. */
    data object FlowClosed : BatchAnswer
}

/**
 * The datagrams one receive was lent: the connection's own queue slots, read in place, or after the end the datagrams
 * held for it, which its caller frees once read ([freeHeld]). Filled inside the connection while a receive is under
 * way and read by that receive's caller once it was answered; one receive runs at a time, and the connection takes the
 * slots back when the next batch is lent, or frees them at its end unless the caller's block still reads them, as
 * its [lease] says. Its lists grow to the most one batch held, then are reused.
 */
@Confined
internal class LentBatch {
    private val buffers = ArrayList<PlatformBuffer>()
    private var lengths = IntArray(INITIAL)

    /** The caller's hold on the slots it was lent, from the lend's answer until its block returns. */
    val lease = BatchLease()

    /** How many datagrams the batch shows: those lent, while its caller reads them; 0 otherwise. */
    private var shown = 0

    /** How many of those shown the receiver took: the next to take is at this index. */
    private var next = 0

    operator fun get(index: Int): ReadBuffer {
        if (index !in 0 until shown) outsideTheBatch()
        return buffers[index].apply {
            position(0)
            setLimit(lengths[index])
        }
    }

    /** Inside: the next batch begins; what the last one held goes back with the slots. */
    fun clear() {
        buffers.clear()
        shown = 0
        next = 0
    }

    /** Inside: [buffer] holds a datagram [length] bytes long. */
    fun add(
        buffer: PlatformBuffer,
        length: Int,
    ) {
        if (buffers.size == lengths.size) lengths = lengths.copyOf(lengths.size * 2)
        lengths[buffers.size] = length
        buffers.add(buffer)
    }

    /** The caller, once answered: its block may read what was lent. */
    fun show(): Int {
        shown = buffers.size
        next = 0
        return shown
    }

    /** How many of the datagrams shown were not delivered yet. */
    fun unread(): Int = shown - next

    /**
     * The receiver takes the next datagram of those shown, publishing it as taken before it is read; false when the
     * connection ended first, which then owns it and the rest: the batch reads as empty from here on, and keeps what was
     * taken so the receiver can free it when its block returns.
     */
    fun takeNext(): Boolean {
        if (lease.take(next)) {
            next++
            return true
        }
        // What the receiver already took stays counted and listed: it frees those once its block returns.
        shown = next
        return false
    }

    /** The datagram [takeNext] took last, from its first byte to its last. */
    fun taken(): ReadBuffer = get(next - 1)

    /**
     * Between two datagrams of one batch: the receiver gives its hold back, so a receiver that never returns holds nothing, and
     * the rest of the batch stays the connection's. [Pause.Lost] when the connection ended while the receiver held it: the
     * receiver frees what it took, and the connection handed the rest on for the receives after the end.
     */
    fun pause(): Pause =
        when (lease.returned()) {
            LentAtEnd.ReceiverFrees -> {
                freeRead(next)
                shown = 0
                next = 0
                Pause.Lost
            }
            LentAtEnd.ConnectionFrees -> Pause.Kept
        }

    /**
     * The caller, as its block returns: the batch reads as empty from here on, the datagrams it did not take are let go
     * (a handler that threw lets go of the rest), and slots it took go back to the connection, or are freed here once the
     * connection ended while the block read them.
     */
    fun hide() {
        val read = next
        if (read < shown) lease.letGo(shown)
        shown = 0
        next = 0
        when (lease.returned()) {
            LentAtEnd.ReceiverFrees -> freeRead(read)
            LentAtEnd.ConnectionFrees -> Unit
        }
    }

    /** The first [count] datagrams, which the receiver took, are freed; the rest are the connection's. */
    private fun freeRead(count: Int) {
        for (index in 0 until count) buffers[index].freeNativeMemory()
        buffers.clear()
    }

    /** The receive after the end, once its block returned: what it was handed from the datagrams held at the end is freed. */
    fun freeHeld() {
        shown = 0
        next = 0
        buffers.forEach { it.freeNativeMemory() }
        buffers.clear()
    }

    private companion object {
        const val INITIAL = 64
    }
}

/** What [LentBatch.pause] left of a batch. */
internal enum class Pause { Kept, Lost }

/** A parked receive the datagram flow's owner can end: what [CoreDatagramChannel.close] wakes. */
internal sealed interface ParkedReceive {
    /** Nothing is parked. */
    data object None : ParkedReceive
}

/**
 * One batch receive: lent every datagram the connection holds, and answered once; with none held it parks, and once
 * datagrams arrived it runs again later in the same pass, so it is lent everything that pass read. A cancellation that
 * comes first resumes the caller at once and takes the parked receive back, ahead of the caller's next receive.
 *
 * Inside the connection only, except [hand], which its caller awaits, and the job watch.
 */
@Confined
internal class BatchOp(
    private val batch: LentBatch,
    private val conn: Conn,
) : ConnWork(),
    BatchWaiter,
    ParkedReceive {
    /** The caller awaits the answer here, in its own frame: [Hand.await] is inline. */
    val hand = Hand<BatchAnswer>()

    override val lease: BatchLease get() = batch.lease
    override val parking = BatchReader.Parked(this)
    private val id = conn.ops.id()

    /** This operation's mark in its connection's trail. */
    val mark: OpMark get() = id.of(OpKind.DatagramBatch)

    /** The cancelling thread: an open receive is answered Cancelled, and taken back from the box. */
    fun cancelled() {
        hand.answer(BatchAnswer.Cancelled, conn.ops, mark, 0L) { conn.submit(Withdraw(), CallerPlace.HandToLoop) }
    }

    /** The flow was closed: the receive answers [BatchAnswer.FlowClosed] if nothing answered first. */
    fun flowClosed() {
        hand.answer(BatchAnswer.FlowClosed, conn.ops, mark, 0L) { conn.submit(Withdraw(), CallerPlace.HandToLoop) }
    }

    override fun run(inside: Inside): Unit =
        guarded(::failed) {
            if (hand.landed(BatchAnswer.Cancelled) || hand.landed(BatchAnswer.FlowClosed)) return
            when (val datagrams = inside.datagrams) {
                is Datagrams.Off -> refused(DatagramRefusal.NotNegotiated)
                is Datagrams.On -> {
                    batch.clear()
                    when (datagrams.box.lend(this) { inside.now() }) {
                        Receipt.Delivered -> {
                            batch.lease.lent()
                            when (settle(BatchAnswer.Taken)) {
                                Landed.First -> Unit
                                Landed.Late -> batch.lease.unlent()
                            }
                        }
                        Receipt.Parked -> conn.ops.parked(mark, 0L, Duration.INFINITE)
                    }
                }
            }
        }

    override fun lent(
        buffer: PlatformBuffer,
        length: Int,
    ) = batch.add(buffer, length)

    /** Inside: datagrams arrived while this was parked; it is lent them when it runs again, after the pass's reads. */
    override fun arrived() = conn.submit(this, CallerPlace.HandToLoop)

    private fun refused(why: DatagramRefusal) =
        settle(BatchAnswer.Failed(Raised.Thrown(QuicDatagramRefused(why)), QuicCloseCircumstance.Ended))

    private fun failed(failure: Exception) {
        settle(BatchAnswer.Failed(Raised.Thrown(failure), QuicCloseCircumstance.Ended))
    }

    override fun connectionEnded(end: ConnEnd) {
        settle(BatchAnswer.Ended(end))
    }

    override fun gone(end: ConnEnd) = connectionEnded(end)

    private fun settle(answer: BatchAnswer): Landed = hand.answer(answer, conn.ops, mark, 0L)

    /** Takes back a receive whose caller was cancelled while it was parked. */
    private inner class Withdraw : ConnWork() {
        override fun run(inside: Inside) {
            when (val datagrams = inside.datagrams) {
                is Datagrams.Off -> Unit
                is Datagrams.On -> datagrams.box.withdraw(this@BatchOp)
            }
        }

        override fun gone(end: ConnEnd) = Unit
    }
}

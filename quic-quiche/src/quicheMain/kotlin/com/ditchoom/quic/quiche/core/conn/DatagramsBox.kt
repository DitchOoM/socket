package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts

/** The most datagrams one batch receive is lent at once, and so the most datagram slots a connection holds. */
internal const val LEND_WINDOW = 256

/**
 * A connection's received RFC 9221 datagrams, inside it only. They stay in quiche's receive queue, [bound] long, until a
 * receive takes them: quiche drops the oldest for the newest when it is full, and the box counts each drop as
 * received but neither read out nor held. A receive is answered from quiche straight into its own memory, else parks
 * until a datagram arrives. A batch receive is lent at most [LEND_WINDOW] datagrams, read into slots the box keeps and
 * read in place, and gives them back as the next batch is lent. One past [incoming] is dropped, counted, when it would
 * be delivered. Behind a [DatagramGate.UntilHandshake] nothing is taken from quiche until the handshake's completion was
 * reported ([opened]), so no datagram that travelled as 0-RTT reaches a receiver of a handshake that never completes.
 * At the end what quiche still holds is read out for the receives after it ([heldAtEnd]), and what a batch was last lent
 * is freed by whoever holds it then: its receiver while its block still reads it, else the box.
 */
@Confined
internal class DatagramBox(
    private val q: QuicheConnRef,
    private val bound: Int,
    incoming: AgeBound,
    factory: BufferFactory,
    private val counts: ConnCounts,
    private var gate: DatagramGate,
) {
    private val spare = ReceiveSlots(factory)
    private val lentOut = ArrayDeque<ReceiveSlot>()
    private val waiting = ArrayDeque<DatagramWaiter>()
    private var reader: BatchReader = BatchReader.Away

    /** The pass time at which the batch reader was told datagrams arrived. */
    var toldAt = Nanos(0L)
        private set

    /** The lease of the receiver [lentOut] was last lent to. */
    private var lessee = BatchLease()
    private val arrivals = arrivalsOf(incoming)

    /** How hard arrivals pressed on quiche's queue, for a receiver that drops. */
    val pressure = DatagramPressure()

    private val tally = DatagramTally(q, counts, pressure)

    /** Answers [waiter] with the oldest datagram quiche holds that is still fresh at [now], else parks it until one arrives. */
    fun receive(
        waiter: DatagramWaiter,
        now: Nanos,
    ): Receipt =
        when (gate) {
            DatagramGate.Open -> if (pull(waiter, now) == Pulled.Got) Receipt.Delivered else parked(waiter)
            DatagramGate.UntilHandshake -> parked(waiter)
        }

    private fun parked(waiter: DatagramWaiter): Receipt {
        waiting.addLast(waiter)
        return Receipt.Parked
    }

    fun withdraw(waiter: DatagramWaiter) {
        waiting.remove(waiter)
    }

    /**
     * Gives back what the last batch was lent, then lends [into] the oldest datagrams quiche holds that are still fresh, at
     * most [LEND_WINDOW], else parks it until one arrives. A batch told datagrams arrived is lent them at the pass's time
     * that told it, so the second run reads no clock; any other lend reads [clock] once.
     */
    inline fun lend(
        into: BatchWaiter,
        clock: () -> Nanos,
    ): Receipt = lendAt(into, if (isTold()) toldAt else clock())

    /** Whether the batch reader was told datagrams arrived and has not taken them. */
    fun isTold(): Boolean =
        when (reader) {
            is BatchReader.Told -> true
            is BatchReader.Away, is BatchReader.Parked -> false
        }

    /** What [lend] does at [now]. */
    fun lendAt(
        into: BatchWaiter,
        now: Nanos,
    ): Receipt {
        while (lentOut.isNotEmpty()) spare.keep(lentOut.removeFirst())
        var left =
            when (gate) {
                DatagramGate.Open -> held(now)
                DatagramGate.UntilHandshake -> 0
            }
        while (left > 0 && lentOut.size < LEND_WINDOW) {
            left--
            val slot =
                when (val taken = spare.take()) {
                    is ReceiveSlot -> taken
                    is ReceiveSlotTake.NoMemory -> break
                }
            val length =
                q.api.connDgramRecvStep(q.handle, slot.bytes.address, slot.bytes.capacity).fold(
                    more = { it },
                    last = { it },
                    nothingYet = {
                        spare.back(slot)
                        break
                    },
                    gone = {
                        spare.back(slot)
                        break
                    },
                    reset = {
                        spare.back(slot)
                        break
                    },
                    error = {
                        spare.back(slot)
                        break
                    },
                )
            tally.pulled()
            when (arrivals.taken(now)) {
                Expiry.Expired -> {
                    spare.back(slot)
                    counts.datagramExpiredIncoming()
                }
                Expiry.Fresh -> {
                    lentOut.addLast(slot)
                    into.lent(slot.bytes.owner, length)
                }
            }
        }
        if (lentOut.isNotEmpty()) {
            reader = BatchReader.Away
            lessee = into.lease
            pressure.lent(lentOut.size)
            return Receipt.Delivered
        }
        reader = into.parking
        return Receipt.Parked
    }

    /** The batch [into] no longer waits. */
    fun withdraw(into: BatchWaiter) {
        when (val parked = reader) {
            is BatchReader.Parked -> if (parked.waiter === into) reader = BatchReader.Away
            is BatchReader.Away, is BatchReader.Told -> Unit
        }
    }

    /** The handshake's completion was reported, at [now]: what quiche holds reaches the receives from here on. */
    fun opened(now: Nanos) {
        gate = DatagramGate.Open
        drain(now)
    }

    /** The datagram slots the box holds, spare and lent: [DATAGRAM_ROOM] bytes each. */
    fun slotsHeld(): Int = spare.size + lentOut.size

    /**
     * Run after every read quiche takes, at its time [now]: the receives parked are answered from quiche, and a parked
     * batch is told datagrams arrived, so it is lent them when it runs again, after the pass's reads.
     */
    fun drain(now: Nanos) {
        when (gate) {
            DatagramGate.Open -> Unit
            DatagramGate.UntilHandshake -> return
        }
        when (val parked = reader) {
            is BatchReader.Parked ->
                if (q.api.hasReadableDgram(q.handle)) {
                    reader = BatchReader.Told
                    toldAt = now
                    parked.waiter.arrived()
                }
            is BatchReader.Away, is BatchReader.Told -> Unit
        }
        when (arrivals) {
            is DatagramArrivals.Stamped -> held(now)
            is DatagramArrivals.Unstamped -> Unit
        }
        while (waiting.isNotEmpty()) {
            val first = waiting.first()
            when (first.interest()) {
                Interest.Withdrawn -> {
                    waiting.removeFirst()
                    first.discard()
                }
                Interest.Wanted ->
                    when (pull(first, now)) {
                        Pulled.Got -> waiting.removeFirst()
                        Pulled.Nothing -> break
                    }
            }
        }
    }

    /** Counts what quiche dropped as of [read], a statistics read made inside the connection just now. */
    fun counted(read: QuicStatsRead) =
        when (read) {
            is QuicStatsRead.Read -> tally.count(read.stats.datagramsReceived, q.api.connDgramRecvQueueLen(q.handle), stood())
            is QuicStatsRead.Ended -> Unit
        }

    /**
     * The connection ended: what quiche dropped is counted, every parked receive is told, and the slots' memory goes;
     * what a batch was last lent goes with its receiver's block when that still reads it.
     */
    fun endAll(end: ConnEnd) {
        tally.fromQuiche(q.api.connDgramRecvQueueLen(q.handle), stood())
        while (waiting.isNotEmpty()) waiting.removeFirst().connectionEnded(end)
        when (val parked = reader) {
            is BatchReader.Parked -> {
                reader = BatchReader.Away
                parked.waiter.connectionEnded(end)
            }
            is BatchReader.Away, is BatchReader.Told -> Unit
        }
        if (lentOut.isNotEmpty()) {
            when (lessee.ended()) {
                LentAtEnd.ReceiverFrees -> lentOut.clear()
                LentAtEnd.ConnectionFrees -> Unit
            }
        }
        lentOut.forEach { it.bytes.free() }
        lentOut.clear()
        spare.freeAll()
    }

    /**
     * At the end at [now], before it is published, as [hold] says: every datagram quiche holds that is still fresh is
     * read out, oldest first, into the box's spare slots and then new memory, for the receives after the end; or they
     * are dropped. Either way the ones not held are counted. At most quiche's queue, [bound], is held.
     */
    fun heldAtEnd(
        now: Nanos,
        hold: DatagramHold,
    ): HeldDatagrams {
        val waiting = held(now)
        if (waiting == 0) return HeldDatagrams.None
        when (hold) {
            DatagramHold.ReadOut -> Unit
            DatagramHold.Drop -> return HeldDatagrams.None.also { counts.datagramsUnheldAtEnd(waiting) }
        }
        when (gate) {
            DatagramGate.Open -> Unit
            DatagramGate.UntilHandshake -> return HeldDatagrams.None.also { counts.datagramsUnheldAtEnd(waiting) }
        }
        val held =
            spare.readOut(q, waiting) {
                tally.pulled()
                arrivals.taken(now).also { if (it == Expiry.Expired) counts.datagramExpiredIncoming() }
            }
        val unheld = q.api.connDgramRecvQueueLen(q.handle)
        if (unheld > 0) counts.datagramsUnheldAtEnd(unheld)
        return held
    }

    /**
     * How many datagrams quiche holds, read at [now]. A full queue may have dropped some, which are counted; an age bound
     * stamps the ones that arrived since it was last read with [now].
     */
    private fun held(now: Nanos): Int {
        val held = q.api.connDgramRecvQueueLen(q.handle)
        val drops = if (held >= bound) tally.fromQuiche(held, stood()) else 0L
        arrivals.read(held, drops, now)
        pressure.held(held)
        return held
    }

    /** Where the batch reader stands, as a drop counted now is told. */
    private fun stood(): ReaderStood =
        when (reader) {
            is BatchReader.Away -> ReaderStood.Away
            is BatchReader.Parked -> ReaderStood.Parked
            is BatchReader.Told -> ReaderStood.Told
        }

    /** Reads quiche's oldest datagram fresh at [now] into [waiter]'s memory, passing over the expired. */
    private fun pull(
        waiter: DatagramWaiter,
        now: Nanos,
    ): Pulled {
        while (true) {
            val length =
                q.api.connDgramRecvStep(q.handle, waiter.address, waiter.capacity).fold(
                    more = { it },
                    last = { it },
                    nothingYet = { return Pulled.Nothing },
                    gone = { return Pulled.Nothing },
                    reset = { return Pulled.Nothing },
                    error = { code ->
                        waiter.refused(code)
                        return Pulled.Got
                    },
                )
            tally.pulled()
            when (arrivals.taken(now)) {
                Expiry.Expired -> counts.datagramExpiredIncoming()
                Expiry.Fresh -> {
                    waiter.arrived(length)
                    return Pulled.Got
                }
            }
        }
    }

    private enum class Pulled { Got, Nothing }
}

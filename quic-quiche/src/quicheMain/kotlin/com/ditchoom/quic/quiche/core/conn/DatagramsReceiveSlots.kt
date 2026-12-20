@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.udp.Addressed
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What [ReceiveSlots.take] found: a [ReceiveSlot], which is its own answer, or no addressable memory could be made. */
internal sealed interface ReceiveSlotTake {
    data object NoMemory : ReceiveSlotTake
}

/** [DATAGRAM_ROOM] bytes a received datagram is read into and lent from. */
@Confined
internal class ReceiveSlot(
    val bytes: NativeBytes,
) : ReceiveSlotTake

/** The spare receive slots of a connection's datagram box, and the memory made for more from [factory]. Inside only. */
@Confined
internal class ReceiveSlots(
    private val factory: BufferFactory,
) {
    private val spare = ArrayDeque<ReceiveSlot>()

    val size: Int get() = spare.size

    /** A spare slot, else one made now. */
    fun take(): ReceiveSlotTake = if (spare.isNotEmpty()) spare.removeFirst() else made()

    /** [slot] went unused: it is the next taken. */
    fun back(slot: ReceiveSlot) = spare.addFirst(slot)

    /** [slot] came back from a lend. */
    fun keep(slot: ReceiveSlot) = spare.addLast(slot)

    fun freeAll() {
        spare.forEach { it.bytes.free() }
        spare.clear()
    }

    /**
     * At the end: the [waiting] datagrams quiche holds, read out oldest first into spare slots and then new memory,
     * each [judged] as it is read, until quiche or the memory runs out. A read that throws leaves every slot spare.
     */
    fun readOut(
        q: QuicheConnRef,
        waiting: Int,
        judged: () -> Expiry,
    ): HeldDatagrams {
        val out = ArrayList<ReceiveSlot>(waiting)
        val lengths = IntArray(waiting)
        var read = ReadOut.Interrupted
        try {
            fill(q, out, lengths, judged)
            read = ReadOut.Done
        } finally {
            when (read) {
                ReadOut.Done -> Unit
                ReadOut.Interrupted -> out.forEach(::keep)
            }
        }
        return if (out.isEmpty()) HeldDatagrams.None else HeldDatagrams(out.map { it.bytes.owner }, lengths)
    }

    private fun fill(
        q: QuicheConnRef,
        out: MutableList<ReceiveSlot>,
        lengths: IntArray,
        judged: () -> Expiry,
    ) {
        while (out.size < lengths.size) {
            val slot =
                when (val taken = take()) {
                    is ReceiveSlot -> taken
                    is ReceiveSlotTake.NoMemory -> return
                }
            val length =
                q.api.connDgramRecvStep(q.handle, slot.bytes.address, slot.bytes.capacity).fold(
                    more = { it },
                    last = { it },
                    nothingYet = { return back(slot) },
                    gone = { return back(slot) },
                    reset = { return back(slot) },
                    error = { return back(slot) },
                )
            when (judged()) {
                Expiry.Expired -> back(slot)
                Expiry.Fresh -> {
                    lengths[out.size] = length
                    out.add(slot)
                }
            }
        }
    }

    /** A new slot from the connection's factory, which the connect checked makes addressable memory. */
    private fun made(): ReceiveSlotTake {
        val buffer = factory.allocate(DATAGRAM_ROOM.bytes)
        return when (val memory = NativeBytes.of(buffer)) {
            is Addressed.Native -> ReceiveSlot(memory.bytes)
            is Addressed.NotAddressable -> {
                buffer.freeNativeMemory()
                ReceiveSlotTake.NoMemory
            }
        }
    }

    private enum class ReadOut { Interrupted, Done }
}

/** Where the batch reader stands: away with what it was last lent, if anything; parked for datagrams; or told they arrived and not yet back. */
internal sealed interface BatchReader {
    data object Away : BatchReader

    class Parked(
        val waiter: BatchWaiter,
    ) : BatchReader

    data object Told : BatchReader
}

/** Who frees what a batch receive was last lent once the connection ended: its receiver, still reading it, or the connection. */
internal enum class LentAtEnd { ReceiverFrees, ConnectionFrees }

/**
 * A batch receiver's hold on the datagram memory it was lent, from the lend's answer until its block returns, as one
 * word: whether the receiver holds lent memory, and whether the connection ended. The connection lends inside; whichever
 * of the block's return and the connection's end comes second frees memory lent when the connection ended.
 */
@Queue
internal class BatchLease {
    private val word = AtomicInt(FREE)

    /** Inside, before the lend is answered: the receiver holds what it was lent until its block returns. */
    fun lent() = set(LENT)

    /** Inside: the lend's answer did not land, so nothing is in the receiver's hands. */
    fun unlent() {
        while (true) {
            val now = word.load()
            if (word.compareAndSet(now, now and LENT.inv())) return
        }
    }

    /** Inside, at the end: whether the receiver still holds what it was lent and frees it, or the connection does. */
    fun ended(): LentAtEnd = if (set(ENDED) and LENT != 0) LentAtEnd.ReceiverFrees else LentAtEnd.ConnectionFrees

    /** The receiver, as its block returns: whether the connection ended while it held its memory, which it then frees. */
    fun returned(): LentAtEnd {
        while (true) {
            val now = word.load()
            if (now and LENT == 0) return LentAtEnd.ConnectionFrees
            if (word.compareAndSet(now, now and LENT.inv())) {
                return if (now and ENDED != 0) LentAtEnd.ReceiverFrees else LentAtEnd.ConnectionFrees
            }
        }
    }

    /**
     * The receiver, between two datagrams of one batch: takes its hold again unless the connection ended while it held none,
     * in which case the connection freed what the batch was lent and the receiver must not read it.
     */
    fun reacquire(): Boolean {
        while (true) {
            val now = word.load()
            if (now and ENDED != 0) return false
            if (word.compareAndSet(now, now or LENT)) return true
        }
    }

    /** Sets [bit]; the word as it was. */
    private fun set(bit: Int): Int {
        while (true) {
            val now = word.load()
            if (word.compareAndSet(now, now or bit)) return now
        }
    }

    private companion object {
        const val FREE = 0
        const val LENT = 1
        const val ENDED = 2
    }
}

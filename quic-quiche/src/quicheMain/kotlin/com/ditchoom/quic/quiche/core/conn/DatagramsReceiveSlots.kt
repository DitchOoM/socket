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
     * At the end: the [first] slots, already read out and in order, then the [waiting] datagrams quiche holds, oldest first, each [judged] as it is
     * read, until quiche or the memory runs out. What is held is a copy ([Rested]): every slot is spare again, also when a read throws.
     */
    fun readOut(
        q: QuicheConnRef,
        first: UnreadLent,
        waiting: Int,
        judged: () -> Expiry,
    ): HeldDatagrams {
        val out = ArrayList<Rested>(first.slots.size + waiting)
        try {
            first.slots.forEachIndexed { at, slot -> out.add(Rested.of(slot.bytes.owner, 0, first.lengths[at])) }
        } finally {
            first.slots.forEach(::keep)
        }
        if (waiting > 0) {
            when (val through = take()) {
                is ReceiveSlot ->
                    try {
                        fill(q, through, out, out.size + waiting, judged)
                    } finally {
                        back(through)
                    }
                is ReceiveSlotTake.NoMemory -> Unit
            }
        }
        return if (out.isEmpty()) HeldDatagrams.None else HeldDatagrams(out, factory)
    }

    private fun fill(
        q: QuicheConnRef,
        through: ReceiveSlot,
        out: MutableList<Rested>,
        most: Int,
        judged: () -> Expiry,
    ) {
        while (out.size < most) {
            val length =
                q.api.connDgramRecvStep(q.handle, through.bytes.address, through.bytes.capacity).fold(
                    more = { it },
                    last = { it },
                    nothingYet = { return },
                    gone = { return },
                    reset = { return },
                    error = { return },
                )
            when (judged()) {
                Expiry.Expired -> Unit
                Expiry.Fresh -> out.add(Rested.of(through.bytes.owner, 0, length))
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
}

/** Where the batch reader stands: away with what it was last lent, if anything; parked for datagrams; or told they arrived and not yet back. */
internal sealed interface BatchReader {
    data object Away : BatchReader

    class Parked(
        val waiter: BatchWaiter,
    ) : BatchReader

    data object Told : BatchReader
}

/** The datagrams a batch was lent that its receiver had not taken when the connection ended: their slots, oldest first, and their lengths. */
internal class UnreadLent(
    val slots: List<ReceiveSlot>,
    val lengths: IntArray,
) {
    companion object {
        val None = UnreadLent(emptyList(), IntArray(0))
    }
}

/** Who frees what a batch receive was last lent once the connection ended: its receiver, still reading it, or the connection. */
internal enum class LentAtEnd { ReceiverFrees, ConnectionFrees }

/** A batch's lease as the connection's end found it: how many of the datagrams lent the receiver had [taken], and who frees those. */
internal class LeaseAtEnd(
    val taken: Int,
    val holder: LentAtEnd,
)

/**
 * A batch receiver's hold on the datagram memory it was lent, from the lend's answer until its block returns, as one
 * word: whether the receiver holds lent memory, whether the connection ended, and how many of the datagrams lent it has
 * taken. The receiver publishes each datagram it takes ([take]) before it reads it; the connection's end ([ended]) stops
 * any later take and reads the count, so every datagram lent is either taken by the receiver, which frees it, or left
 * for the connection to hand on to the receives after the end: none is both and none is neither. Whichever of the
 * block's return and the connection's end comes second frees the memory the receiver took.
 */
@Queue
internal class BatchLease {
    private val word = AtomicInt(FREE)

    /** Inside, before the lend is answered: the receiver holds what it was lent until its block returns, with none taken. */
    fun lent() = word.store(LENT)

    /** Inside: the lend's answer did not land, so nothing is in the receiver's hands. */
    fun unlent() {
        while (true) {
            val now = word.load()
            if (word.compareAndSet(now, now and LENT.inv())) return
        }
    }

    /** Inside, at the end: how many the receiver took, and whether it still holds them and frees them, or the connection does. */
    fun ended(): LeaseAtEnd {
        val before = set(ENDED)
        return LeaseAtEnd(before ushr TAKEN_SHIFT, if (before and LENT != 0) LentAtEnd.ReceiverFrees else LentAtEnd.ConnectionFrees)
    }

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
     * The receiver takes the datagram at [index] of the batch and holds its memory again: false when the connection ended
     * first, which then owns that datagram and every one after it, and the receiver must not read it.
     */
    fun take(index: Int): Boolean {
        while (true) {
            val now = word.load()
            if (now and ENDED != 0) return false
            if (word.compareAndSet(now, LENT or ((index + 1) shl TAKEN_SHIFT))) return true
        }
    }

    /** The receiver lets go of the datagrams after the first [count], which it will not take: they are not handed on at the end. */
    fun letGo(count: Int) {
        while (true) {
            val now = word.load()
            if (now and ENDED != 0) return
            if (word.compareAndSet(now, (now and FLAGS) or (count shl TAKEN_SHIFT))) return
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
        const val FLAGS = 3
        const val TAKEN_SHIFT = 2
    }
}

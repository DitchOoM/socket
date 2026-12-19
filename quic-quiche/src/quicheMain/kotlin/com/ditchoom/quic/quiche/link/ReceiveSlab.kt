package com.ditchoom.quic.quiche.link

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ArrivedHopLimit
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.KernelArrival
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The block one link receives into: [slots] equal slots of [slotBytes], slot `i` starting at `i * slotBytes`, which is how a link's
 * [ReceiveRecords] lays its records. Each slot is a [ReceiveBuffer] made once ([sliceAt]), a window of the block, so a read hands
 * quiche the very bytes the kernel wrote and allocates nothing.
 *
 * One loop's links share a slab (see [SlabSource]). A slot is free again once the read that filled it was delivered: quiche reads a datagram synchronously inside the connection's
 * receive (and a connection whose turn is held by a caller copies the datagram first), and the loop releases the batch right after
 * delivering it, before the next read.
 */
@OptIn(InternalIoApi::class)
internal class ReceiveSlab(
    private val bytes: NativeBytes,
    val slots: Int,
    val slotBytes: Int,
) {
    init {
        // A slab holds at least one slot, and every slot fits the memory it is carved from.
        if (slots < 1 || slotBytes < 1 || slots.toLong() * slotBytes > bytes.capacity) {
            throw SlabDoesNotFit(slots, slotBytes, bytes.capacity)
        }
    }

    val memory: PlatformBuffer get() = bytes.owner

    private val slices = Array(slots) { ReceiveBuffer(it, bytes.window(it * slotBytes, slotBytes)) }

    fun sliceAt(slot: Int): ReceiveBuffer = slices[slot]

    /** Releases the block; the slices are not used afterwards. */
    fun free() = bytes.free()
}

/** The connect failed because the loop's receive slab could not be made: [failure] is why. */
internal class LinkSlabFailed(
    failure: Throwable,
) : IllegalStateException(failure)

/** What asking a [SlabSource] for its slab came to. */
internal sealed interface SlabMade {
    class Made(
        val slab: ReceiveSlab,
    ) : SlabMade

    /** The factory threw or made memory without an address, or the source was freed with its loop. */
    class Failed(
        val failure: Throwable,
    ) : SlabMade
}

/**
 * The one receive slab the link-lane sockets of a loop share, made from the loop's buffer factory by the first of them and freed
 * with the loop. A loop reads one socket at a time and hands the read on before it makes the next, so the sockets need no slab each;
 * a connection holds none, so an idle one costs no receive memory. [slots] and [slotBytes] are the loop's batch: what its datagram
 * class says a datagram can be.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class SlabSource(
    private val limits: BatchLimits,
    private val factory: BufferFactory,
) {
    private val state = AtomicReference<Held>(Held.Nothing)

    private sealed interface Held {
        data object Nothing : Held

        class Slab(
            val slab: ReceiveSlab,
        ) : Held

        data object Freed : Held
    }

    /** The slab, made by the first call. Any thread. */
    fun slab(): SlabMade {
        while (true) {
            when (val seen = state.load()) {
                is Held.Slab -> return SlabMade.Made(seen.slab)
                is Held.Freed -> return SlabMade.Failed(SlabSourceStopped())
                is Held.Nothing -> {
                    val made =
                        when (val bytes = factory.nativeBytes(limits.maxDatagrams * limits.maxDatagramSize)) {
                            is MadeMemory.Made -> ReceiveSlab(bytes.bytes, limits.maxDatagrams, limits.maxDatagramSize)
                            is MadeMemory.Failed -> return SlabMade.Failed(bytes.failure)
                        }
                    if (state.compareAndSet(seen, Held.Slab(made))) return SlabMade.Made(made)
                    made.free()
                }
            }
        }
    }

    /** The loop stopped: frees the slab, if one was made. Once. */
    fun free() {
        when (val seen = state.exchange(Held.Freed)) {
            is Held.Slab -> seen.slab.free()
            is Held.Nothing, is Held.Freed -> Unit
        }
    }
}

/**
 * A link's receive records over a [ReceiveSlab]: what a call filled, by slot. One call at a time, on the loop's thread; reused,
 * so a read allocates nothing.
 */
@OptIn(InternalIoApi::class)
internal class SlabRecords(
    private val slab: ReceiveSlab,
    /** How many records a call of this link takes at most: the slab's slots, or fewer where the link carries fewer. */
    private val slots: Int,
) : ReceiveRecords {
    /** How many records a call takes at most. */
    val maxRecords: Int get() = slots

    override var capacity = slots
        private set
    override val slotBytes: Int get() = slab.slotBytes
    override val memory: PlatformBuffer get() = slab.memory

    /** How many records the last call filled, and how many datagrams it dropped for being longer than a slot. */
    var filled = 0
        private set
    var truncated = 0
        private set

    private val at = IntArray(slots)
    private val lengths = IntArray(slots)
    private val peers = Array(slots) { PeerKey.Unknown }
    private val arrivals = Array(slots) { PeerKey.Unknown }

    /** The call that follows asks for [room] records, at most the slab's. */
    fun begin(room: Int) {
        capacity = minOf(room, slots)
        filled = 0
        truncated = 0
    }

    /** The slab slot of record [index] of the last call. */
    fun slotOf(index: Int): Int = at[index]

    fun lengthOf(index: Int): Int = lengths[index]

    fun peerOf(index: Int): PeerKey = peers[index]

    /** The local address record [index] was sent to, where the link tells ([PeerKey.Unknown] where it does not). */
    fun arrivedOf(index: Int): PeerKey = arrivals[index]

    override fun truncated() {
        truncated++
    }

    override fun fill(
        index: Int,
        offset: Int,
        length: Int,
        peer: PeerKey,
        arrivedOn: PeerKey,
        mark: EcnMark,
        arrival: KernelArrival,
        hopLimit: ArrivedHopLimit,
    ) {
        if (index >= slots) return
        at[index] = offset / slab.slotBytes
        lengths[index] = length
        peers[index] = peer
        arrivals[index] = arrivedOn
        if (index >= filled) filled = index + 1
    }
}

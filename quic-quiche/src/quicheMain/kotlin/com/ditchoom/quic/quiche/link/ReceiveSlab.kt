package com.ditchoom.quic.quiche.link

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.PeerKeys
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer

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

/**
 * A link's receive records over a [ReceiveSlab]: what a call filled, by slot. One call at a time, on the loop's thread; reused,
 * so a read allocates nothing.
 */
@OptIn(InternalIoApi::class)
internal class SlabRecords(
    private val slab: ReceiveSlab,
    /** How many records a call of this link takes at most: the slab's slots, or fewer where the link carries fewer. */
    private val slots: Int,
    /** How many different senders its key cache is made for: a socket connected to one peer hears one, a server's hears many. */
    keyCache: Int = ReceiveKeys.MANY,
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

    // A datagram's sender and local end are kept as the bits the link gave; a key is made of them (from a cache) only when asked.
    private val keys = PeerKeys(keyCache)
    private val peerFamilies = Array(slots) { PeerFamily.Unknown }
    private val peerPorts = IntArray(slots)
    private val peerHis = LongArray(slots)
    private val peerLos = LongArray(slots)
    private val peerScopes = IntArray(slots)
    private val arrivalFamilies = Array(slots) { PeerFamily.Unknown }
    private val arrivalPorts = IntArray(slots)
    private val arrivalHis = LongArray(slots)
    private val arrivalLos = LongArray(slots)
    private val arrivalScopes = IntArray(slots)

    /** The call that follows asks for [room] records, at most the slab's. */
    fun begin(room: Int) {
        capacity = minOf(room, slots)
        filled = 0
        truncated = 0
    }

    /** The slab slot of record [index] of the last call. */
    fun slotOf(index: Int): Int = at[index]

    fun lengthOf(index: Int): Int = lengths[index]

    fun peerOf(index: Int): PeerKey = keys.of(peerFamilies[index], peerPorts[index], peerHis[index], peerLos[index], peerScopes[index])

    /** The local address record [index] was sent to, where the link tells ([PeerKey.Unknown] where it does not). */
    fun arrivedOf(index: Int): PeerKey =
        keys.of(arrivalFamilies[index], arrivalPorts[index], arrivalHis[index], arrivalLos[index], arrivalScopes[index])

    override fun truncated(
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        truncated++
    }

    override fun fill(
        index: Int,
        offset: Int,
        length: Int,
    ) {
        if (index >= slots) return
        at[index] = offset / slab.slotBytes
        lengths[index] = length
        arrivalFamilies[index] = PeerFamily.Unknown
        if (index >= filled) filled = index + 1
    }

    override fun from(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        if (index >= slots) return
        peerFamilies[index] = family
        peerPorts[index] = port
        peerHis[index] = hi
        peerLos[index] = lo
        peerScopes[index] = scope
    }

    override fun arrivedOn(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        if (index >= slots) return
        arrivalFamilies[index] = family
        arrivalPorts[index] = port
        arrivalHis[index] = hi
        arrivalLos[index] = lo
        arrivalScopes[index] = scope
    }
}

/** The sizes of a link's cache of the keys of the senders it hears. */
internal object ReceiveKeys {
    /** A socket connected to its one peer. */
    const val ONE = 1

    /** A socket that hears whoever writes to it. */
    const val MANY = 256
}

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.EngineApi

/**
 * The receive side of one link, ready to use: [capacity] slots of [slotBytes] bytes in one block of memory from [factory]
 * (the one memory block the link fills), and what a pass learned about each datagram. The caller passes it to
 * [DatagramLink.receive], then reads each filled slot: [peer], [arrivedOn], [mark], [length], and the bytes as [view].
 *
 * Addresses are kept as the bits a link gave ([fromFamily], [fromPort], [fromHi], [fromLo], [fromScope] and the same for the end it
 * arrived on and the group): a pass makes no object for them, whatever the number of peers. [peer], [arrivedOn] and [group] make a
 * [PeerKey] of them through a cache of [cachedPeers] keys, for the reader that keeps one (the machine layer, with a limited number of
 * peers); a reader with an unbounded number of peers reads the bits and never asks.
 *
 * [view] is one buffer per slot, made with the inbox and covering that slot alone, so a datagram costs no object: its position is the
 * datagram's first byte and its limit the byte after its last. The window is valid until the next [view] or [release], which leave it
 * empty; the bytes are valid until the next pass. A reader that keeps a datagram copies it. One thread uses an inbox at a time.
 */
@EngineApi
class DatagramInbox(
    factory: BufferFactory,
    override val capacity: Int,
    override val slotBytes: Int,
    cachedPeers: Int = DEFAULT_CACHED_PEERS,
) : ReceiveRecords {
    init {
        require(capacity >= 1) { "an inbox has at least one slot: $capacity" }
        require(slotBytes >= 1) { "a slot has at least one byte: $slotBytes" }
        require(capacity.toLong() * slotBytes <= Int.MAX_VALUE) { "an inbox of $capacity slots of $slotBytes bytes is over 2 GiB" }
    }

    override val memory: PlatformBuffer = factory.allocate((capacity * slotBytes).bytes)

    // Slices of the storage itself: one of a pool's handle would hold the buffer out of its pool until freed.
    private val windows = memory.unwrapFully().let { storage -> Array(capacity) { storage.slice(it * slotBytes, slotBytes) } }

    /** The slot whose window [view] last lent, or [ABSENT]. */
    private var lent = ABSENT

    /** How many datagrams links cut so far because they were larger than a slot: dropped, and counted here instead. */
    var truncatedCount: Long = 0L
        private set

    // Who sent what was cut since the last forgetCut, as many as a pass can cut.
    private val cutSenders = AddressBits(capacity)

    /** How many senders of cut datagrams are kept: [cutPeer] names each. */
    internal var cutCount: Int = 0
        private set

    override fun truncated(
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        truncatedCount++
        if (cutCount < capacity) cutSenders.set(cutCount++, family, port, hi, lo, scope)
    }

    internal fun cutPeer(
        index: Int,
        keys: PeerKeys,
    ): PeerKey = cutSenders.key(index, keys)

    internal fun forgetCut() {
        cutCount = 0
    }

    private val keys = PeerKeys(cachedPeers)
    private val senders = AddressBits(capacity)
    private val arrivals = AddressBits(capacity)
    private val groups = AddressBits(capacity)
    private val marks = Array(capacity) { Ecn.Unknown }

    // The two value types are kept as the numbers they hold: an array of them would box each one stored.
    private val vias = IntArray(capacity)
    private val hops = IntArray(capacity) { ABSENT }
    private val offsets = IntArray(capacity)
    private val lengths = IntArray(capacity)

    override fun fill(
        index: Int,
        offset: Int,
        length: Int,
    ) {
        check(index in 0 until capacity) { "slot $index is not one of $capacity" }
        check(length in 0..slotBytes && offset in 0..<capacity * slotBytes && offset % slotBytes + length <= slotBytes) {
            "slot $index: $length bytes at $offset does not fit a slot of $slotBytes"
        }
        offsets[index] = offset
        lengths[index] = length
        senders.clear(index)
        arrivals.clear(index)
        groups.clear(index)
        marks[index] = Ecn.Unknown
        vias[index] = Via.UNKNOWN_RAW
        hops[index] = ABSENT
    }

    override fun from(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ): Unit = senders.set(index, family, port, hi, lo, scope)

    override fun arrivedOn(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ): Unit = arrivals.set(index, family, port, hi, lo, scope)

    override fun group(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ): Unit = groups.set(index, family, port, hi, lo, scope)

    override fun via(
        index: Int,
        via: Via,
    ) {
        vias[index] = via.raw
    }

    override fun mark(
        index: Int,
        mark: Ecn,
    ) {
        marks[index] = mark
    }

    override fun hopLimit(
        index: Int,
        hops: HopLimit,
    ) {
        this.hops[index] = hops.fold(known = { it }, unknown = { ABSENT })
    }

    /** The family of slot [index]'s sender. */
    fun fromFamily(index: Int): PeerFamily = senders.family(index)

    fun fromPort(index: Int): Int = senders.port(index)

    fun fromHi(index: Int): Long = senders.hi(index)

    fun fromLo(index: Int): Long = senders.lo(index)

    fun fromScope(index: Int): Int = senders.scope(index)

    /** Where slot [index]'s datagram came from, as a key: made on a miss of the cache, never per datagram of a peer already seen. */
    fun peer(index: Int): PeerKey = peer(index, keys)

    /** As [peer], for a reader that keeps its own cache: an inbox several readers share remembers none of their peers. */
    @InternalIoApi
    fun peer(
        index: Int,
        keys: PeerKeys,
    ): PeerKey = senders.key(index, keys)

    /** The local end slot [index]'s datagram arrived on, or [PeerKey.Unknown] where the link did not tell. */
    fun arrivedOn(index: Int): PeerKey = arrivedOn(index, keys)

    @InternalIoApi
    fun arrivedOn(
        index: Int,
        keys: PeerKeys,
    ): PeerKey = arrivals.key(index, keys)

    /** The multicast group slot [index]'s datagram was sent to, or [PeerKey.Unknown] for a unicast datagram or a link that does not tell. */
    fun group(index: Int): PeerKey = group(index, keys)

    @InternalIoApi
    fun group(
        index: Int,
        keys: PeerKeys,
    ): PeerKey = groups.key(index, keys)

    fun via(index: Int): Via = Via.fromRaw(vias[index])

    fun mark(index: Int): Ecn = marks[index]

    fun hopLimit(index: Int): HopLimit = if (hops[index] < 0) HopLimit.Unknown else HopLimit.of(hops[index])

    /** The payload length of slot [index]. */
    fun length(index: Int): Int = lengths[index]

    /**
     * Slot [index]'s datagram as a window on its slot: see the class doc. Allocates nothing.
     */
    fun view(index: Int): ReadBuffer {
        shut()
        val slot = offsets[index] / slotBytes
        val at = offsets[index] - slot * slotBytes
        val window = windows[slot]
        lent = slot
        window.setLimit(slotBytes)
        window.position(at)
        window.setLimit(at + lengths[index])
        return window
    }

    /** The window last lent is empty from now on: whoever kept it reads nothing, whatever the slot holds next. */
    private fun shut() {
        if (lent == ABSENT) return
        val window = windows[lent]
        lent = ABSENT
        window.position(0)
        window.setLimit(0)
    }

    /** Ends the last [view]. */
    fun release(): Unit = shut()

    /** Frees the block. The inbox is not used afterwards. */
    fun free(): Unit = memory.freeNativeMemory()

    private companion object {
        const val ABSENT = -1
        const val DEFAULT_CACHED_PEERS = 256
    }
}

/** One address per slot, kept as primitives. */
private class AddressBits(
    capacity: Int,
) {
    private val families = Array(capacity) { PeerFamily.Unknown }
    private val ports = IntArray(capacity)
    private val his = LongArray(capacity)
    private val los = LongArray(capacity)
    private val scopes = IntArray(capacity)

    fun set(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        families[index] = family
        ports[index] = port
        his[index] = hi
        los[index] = lo
        scopes[index] = scope
    }

    fun clear(index: Int) = set(index, PeerFamily.Unknown, 0, 0L, 0L, 0)

    fun family(index: Int): PeerFamily = families[index]

    fun port(index: Int): Int = ports[index]

    fun hi(index: Int): Long = his[index]

    fun lo(index: Int): Long = los[index]

    fun scope(index: Int): Int = scopes[index]

    fun key(
        index: Int,
        keys: PeerKeys,
    ): PeerKey = keys.of(families[index], ports[index], his[index], los[index], scopes[index])
}

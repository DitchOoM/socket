package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi

/**
 * The receive side of one link, ready to use: [capacity] slots of [slotBytes] bytes in one block of memory from [factory]
 * (the one memory block the link fills), and what a pass learned about each datagram. The caller passes it to
 * [DatagramLink.receive], then reads each filled slot: [peer], [arrivedOn], [mark], [length], and the bytes as [view].
 *
 * [view] is one buffer, the block itself, windowed on the slot: its position is the datagram's first byte and its limit
 * the byte after its last, so a datagram costs no object. The window is valid until the next [view] or [release]; the
 * bytes are valid until the next pass. A reader that keeps a datagram copies it. One thread uses an inbox at a time.
 */
@InternalIoApi
class DatagramInbox(
    factory: BufferFactory,
    override val capacity: Int,
    override val slotBytes: Int,
) : ReceiveRecords {
    init {
        require(capacity >= 1) { "an inbox has at least one slot: $capacity" }
        require(slotBytes >= 1) { "a slot has at least one byte: $slotBytes" }
        require(capacity.toLong() * slotBytes <= Int.MAX_VALUE) { "an inbox of $capacity slots of $slotBytes bytes is over 2 GiB" }
    }

    override val memory: PlatformBuffer = factory.allocate((capacity * slotBytes).bytes)

    /** How many datagrams links cut so far because they were larger than a slot: dropped, and counted here instead. */
    var truncatedCount: Long = 0L
        private set

    override fun truncated() {
        truncatedCount++
    }

    private val peers = Array(capacity) { PeerKey.Unknown }
    private val arrivals = Array(capacity) { PeerKey.Unknown }
    private val marks = Array(capacity) { EcnMark.Unknown }

    // The two value types are kept as the numbers they hold: an array of them would box each one stored.
    private val stamps = LongArray(capacity) { ABSENT }
    private val hops = IntArray(capacity) { ABSENT.toInt() }
    private val offsets = IntArray(capacity)
    private val lengths = IntArray(capacity)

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
        check(index in 0 until capacity) { "slot $index is not one of $capacity" }
        check(length in 0..slotBytes && offset >= 0 && offset + length <= memory.capacity) {
            "slot $index: $length bytes at $offset does not fit a slot of $slotBytes"
        }
        offsets[index] = offset
        lengths[index] = length
        peers[index] = peer
        arrivals[index] = arrivedOn
        marks[index] = mark
        stamps[index] = if (arrival.isStamped) arrival.nanos else ABSENT
        hops[index] = if (hopLimit.isReported) hopLimit.value else ABSENT.toInt()
    }

    /** Where slot [index]'s datagram came from. */
    fun peer(index: Int): PeerKey = peers[index]

    /** The local end slot [index]'s datagram arrived on, or [PeerKey.Unknown] where the link did not tell. */
    fun arrivedOn(index: Int): PeerKey = arrivals[index]

    fun mark(index: Int): EcnMark = marks[index]

    fun arrival(index: Int): KernelArrival = if (stamps[index] == ABSENT) KernelArrival.Absent else KernelArrival.of(stamps[index])

    fun hopLimit(index: Int): ArrivedHopLimit = if (hops[index] < 0) ArrivedHopLimit.Absent else ArrivedHopLimit.of(hops[index])

    /** The payload length of slot [index]. */
    fun length(index: Int): Int = lengths[index]

    /**
     * Slot [index]'s datagram as a window on the block: see the class doc. Allocates nothing.
     */
    fun view(index: Int): ReadBuffer {
        memory.setLimit(memory.capacity)
        memory.position(offsets[index])
        memory.setLimit(offsets[index] + lengths[index])
        return memory
    }

    /** Opens the window back to the whole block, for the next pass. */
    fun release() {
        memory.position(0)
        memory.setLimit(memory.capacity)
    }

    /** Frees the block. The inbox is not used afterwards. */
    fun free() = memory.freeNativeMemory()

    private companion object {
        const val ABSENT = -1L
    }
}

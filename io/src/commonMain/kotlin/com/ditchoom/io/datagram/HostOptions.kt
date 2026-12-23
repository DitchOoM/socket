@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch

/**
 * The memory datagrams are received into and written from, in each direction: [count] slots of [bytes]. A datagram larger than a slot is
 * dropped and told ([DatagramMachine.onCut]).
 */
@InternalIoApi
class DatagramSlots private constructor(
    val count: Int,
    val bytes: ByteCount,
) {
    internal val slotBytes: Int = bytes.inWholeBytes.toInt()

    override fun equals(other: Any?): Boolean = other is DatagramSlots && other.count == count && other.bytes == bytes

    override fun hashCode(): Int = 31 * count + slotBytes

    override fun toString(): String = "DatagramSlots($count of $bytes)"

    @InternalIoApi
    companion object {
        private val COUNTS = 1L..32_768L

        /** The most payload a UDP datagram carries is 65,527 bytes, over IPv6. */
        private val SIZES = 1L..65_527L

        /** @throws OutOfRange for a [count] outside 1 to 32,768 or a size outside 1 to 65,527 bytes. */
        fun of(
            count: Int,
            bytes: ByteCount,
        ): DatagramSlots {
            if (count.toLong() !in COUNTS) throw OutOfRange(RangedValue.SlotCount, count.toLong(), COUNTS)
            if (bytes.inWholeBytes !in SIZES) throw OutOfRange(RangedValue.SlotBytes, bytes.inWholeBytes, SIZES)
            return DatagramSlots(count, bytes)
        }

        /** 16 slots of 1,500 bytes: whole Ethernet frames, a few at a time. */
        val Standard: DatagramSlots = of(16, 1500.bytes)
    }
}

/** Whose memory a host's datagrams use. */
@InternalIoApi
sealed interface HostSlots {
    /** [DatagramSlots.Standard] for each link of a host of its own; on a shared loop the loop's memory, which every host there uses in turn. */
    data object Given : HostSlots

    /** Memory of the host's own, for each of its links as long as it is hosted. */
    class Own internal constructor(
        val slots: DatagramSlots,
    ) : HostSlots
}

/** How a [DatagramHost] runs its machine. */
@InternalIoApi
class HostOptions private constructor(
    val slots: HostSlots,
    /** How many peers' keys the host keeps. A datagram of a peer it keeps makes nothing; one of another makes a key of 40 bytes. */
    val cachedPeers: Int,
    /** Who is told what the links do ([DatagramLayer]): [Watch.Off] costs one type check where a fact would be made. */
    val watch: Watch,
) {
    /** Memory of the host's own: [slots] for each link in each direction. */
    fun withSlots(slots: DatagramSlots): HostOptions = HostOptions(HostSlots.Own(slots), cachedPeers, watch)

    /** @throws OutOfRange for a number outside 1 to 1,048,576. */
    fun withCachedPeers(cachedPeers: Int): HostOptions {
        if (cachedPeers.toLong() !in PEERS) throw OutOfRange(RangedValue.PeerCacheSize, cachedPeers.toLong(), PEERS)
        return HostOptions(slots, cachedPeers, watch)
    }

    fun withWatch(watch: Watch): HostOptions = HostOptions(slots, cachedPeers, watch)

    @InternalIoApi
    companion object {
        private val PEERS = 1L..1_048_576L

        /** The slots given, 64 peers, nobody watching. */
        val Default: HostOptions = HostOptions(HostSlots.Given, 64, Watch.Off)
    }
}

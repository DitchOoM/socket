package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.udp.BatchLimits

/**
 * The largest datagram a loop's buffers hold, and so the memory it takes. A loop's receive slots, send batches, lanes
 * and copy slots are each sized by it, so a loop that never carries more than an Ethernet frame does not pay for jumbo
 * datagrams: [Standard] takes about 0.4 MB a loop, [Jumbo] about 2.5 MB.
 */
internal enum class DatagramClass(
    /** The largest UDP payload a socket of this class receives whole. */
    val bytes: Int,
    /** A lane's batch memory: about ten of this class's datagrams. */
    val laneBytes: Int,
) {
    /** An Ethernet frame's datagram: every path without jumbo frames. */
    Standard(STANDARD_DATAGRAM, 16 * 1024),

    /** A 9000-byte jumbo frame's datagram: a LAN, a Thunderbolt bridge or loopback. */
    Jumbo(MAX_DATAGRAM, 96 * 1024),
    ;

    /** A receive slot: one byte past [bytes], so a receive that cannot say it cut a datagram shows one as longer. */
    val receiveSlotBytes: Int = bytes + 1

    /** The batch a loop collects for the network in one serve. */
    val sendLimits: BatchLimits = BatchLimits(maxDatagrams = SEND_DATAGRAMS, maxDatagramSize = bytes)

    val sendBytes: Int = SEND_DATAGRAMS * bytes

    /** A caller lane's batch. */
    val laneLimits: BatchLimits = BatchLimits(maxDatagrams = laneBytes / bytes, maxDatagramSize = bytes)

    companion object {
        /** The class whose buffers hold a payload of [payload] bytes. */
        fun holding(payload: Int): DatagramClass = if (payload <= STANDARD_DATAGRAM) Standard else Jumbo
    }
}

/** The datagrams a loop's send batch holds. */
private const val SEND_DATAGRAMS = 64

/** An Ethernet frame's datagram: 1500 bytes, which holds the 1472-byte UDP payload a 1500-byte MTU carries over IPv4. */
internal const val STANDARD_DATAGRAM = 1500

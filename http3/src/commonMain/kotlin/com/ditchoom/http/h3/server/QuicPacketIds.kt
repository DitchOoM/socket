package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.tunnel.number

/**
 * The connection ids of a QUIC packet of any version (RFC 8999 section 5), as much of them as shows that somebody received what was sent to it:
 * a server chooses an id, says it in its first packets, and whoever got those puts it in front of its own. A packet of another protocol has
 * none that fits.
 */
internal object QuicPacketIds {
    /** No id: this is no value of one but by a chance of 2 to the 64. */
    const val NONE = 0L

    /** The octets that are compared. A shorter id proves nothing (RFC 9000 section 8.1 asks for 64 bits). */
    private const val COMPARED = 8
    private const val LONG_FORM = 0x80
    private const val VERSION_OCTETS = 4

    /**
     * The id that the sender of [packet] chose for itself, or [NONE]: only a long header says one, and a Version Negotiation packet (version 0)
     * gives back what the other end sent, which proves nothing.
     */
    fun chosenIn(packet: ReadBuffer): Long {
        val at = packet.position()
        val end = at + packet.remaining()
        val lengthOfTo = at + 1 + VERSION_OCTETS
        if (lengthOfTo >= end || !isLong(packet, at) || number(packet, at + 1, VERSION_OCTETS) == 0L) return NONE
        val lengthOfFrom = lengthOfTo + 1 + octet(packet, lengthOfTo)
        if (lengthOfFrom + COMPARED >= end || octet(packet, lengthOfFrom) < COMPARED) return NONE
        return number(packet, lengthOfFrom + 1, COMPARED)
    }

    /** Whether [packet] is addressed to [id], which the other end chose. */
    fun isTo(
        id: Long,
        packet: ReadBuffer,
    ): Boolean {
        val at = packet.position()
        val end = at + packet.remaining()
        if (id == NONE || at >= end) return false
        val first = if (isLong(packet, at)) at + 1 + VERSION_OCTETS + 1 else at + 1
        if (first + COMPARED > end) return false
        if (first != at + 1 && octet(packet, first - 1) < COMPARED) return false
        return number(packet, first, COMPARED) == id
    }

    private fun isLong(
        packet: ReadBuffer,
        at: Int,
    ): Boolean = octet(packet, at) and LONG_FORM != 0

    private fun octet(
        packet: ReadBuffer,
        at: Int,
    ): Int = packet[at].toInt() and 0xFF
}

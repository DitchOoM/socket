package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey

/**
 * The [PeerKey]s a link has made, found by the family, port and address bits a receive record holds, with no object made for
 * the lookup: a sender heard before costs a probe and no allocation, and its key is the one object made the first time. A table
 * that holds [limit] keys starts over, as the JDK link's does, so a link that hears from every address of the internet keeps
 * a bounded few.
 */
@OptIn(InternalIoApi::class)
internal class PeerKeyTable(
    private val limit: Int,
) {
    private val slots = arrayOfNulls<PeerKey>(capacityFor(limit))
    private val mask = slots.size - 1
    private var held = 0

    /** The key for these bits: the one made before, or a new one that is kept. [family] is 4 or 6 as qnet writes it; any other is [PeerKey.Unknown]. */
    fun keyOf(
        family: Int,
        port: Int,
        hi: Long,
        lo: Long,
    ): PeerKey {
        val wanted =
            when (family) {
                4 -> PeerFamily.V4
                6 -> PeerFamily.V6
                else -> return PeerKey.Unknown
            }
        var at = hashOf(family, port, hi, lo) and mask
        while (true) {
            val key = slots[at] ?: break
            if (key.family == wanted && key.port == port && key.hi == hi && key.lo == lo) return key
            at = (at + 1) and mask
        }
        if (held >= limit) {
            slots.fill(null)
            held = 0
            at = hashOf(family, port, hi, lo) and mask
        }
        val made = if (wanted == PeerFamily.V4) PeerKey.v4(port, lo) else PeerKey.v6(port, hi, lo)
        slots[at] = made
        held++
        return made
    }

    private fun hashOf(
        family: Int,
        port: Int,
        hi: Long,
        lo: Long,
    ): Int {
        var h = family
        h = 31 * h + port
        h = 31 * h + (hi xor (hi ushr 32)).toInt()
        h = 31 * h + (lo xor (lo ushr 32)).toInt()
        return h xor (h ushr 16)
    }

    private companion object {
        /** A power of two at least twice [limit], so a probe always finds an empty slot. */
        fun capacityFor(limit: Int): Int {
            require(limit >= 1) { "a table holds at least one key: $limit" }
            var size = 4
            while (size < limit * 2) size *= 2
            return size
        }
    }
}

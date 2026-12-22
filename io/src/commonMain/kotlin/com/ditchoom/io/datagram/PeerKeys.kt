package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi

/**
 * A small cache that turns address bits into the [PeerKey] that holds them, for a reader that has few peers (the machine layer's host)
 * and keeps keys. A key is made on a miss and kept: a datagram of a peer already seen costs no object. The cache has a fixed size and
 * never clears itself, so what a datagram costs does not depend on how many peers a link has heard: a reader that sees more peers than
 * [capacity] pays one key per miss, and a reader with an unbounded number of peers reads the bits and makes none.
 *
 * One thread uses it at a time.
 */
@InternalIoApi
class PeerKeys(
    capacity: Int,
) {
    private val size: Int = tableSizeFor(capacity)
    private val mask = size - 1
    private val slots = Array(size) { PeerKey.Unknown }

    /** The key of these bits: the cached one, or a new one that is cached. [PeerFamily.Unknown] is [PeerKey.Unknown]. */
    fun of(
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ): PeerKey = if (family == PeerFamily.V4) found(family, port, 0L, lo, 0) else found(family, port, hi, lo, scope)

    private fun found(
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ): PeerKey {
        if (family == PeerFamily.Unknown) return PeerKey.Unknown
        var at = hashOf(family, port, hi, lo, scope) and mask
        var probes = 0
        while (probes < PROBES) {
            val held = slots[at]
            if (held.family == PeerFamily.Unknown) return made(at, family, port, hi, lo, scope)
            if (held.family == family && held.port == port && held.lo == lo && held.hi == hi && held.scope == scope) return held
            at = (at + 1) and mask
            probes++
        }
        return made((hashOf(family, port, hi, lo, scope) and mask), family, port, hi, lo, scope)
    }

    private fun made(
        at: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ): PeerKey {
        val key = if (family == PeerFamily.V4) PeerKey.v4(port, lo) else PeerKey.v6(port, hi, lo, scope)
        slots[at] = key
        return key
    }

    private companion object {
        const val PROBES = 4

        fun tableSizeFor(capacity: Int): Int {
            if (capacity < 1) throw OutOfRange(RangedValue.PeerCacheSize, capacity.toLong(), 1L..Int.MAX_VALUE)
            var n = 4
            while (n < capacity * 2 && n < (1 shl 24)) n = n shl 1
            return n
        }

        fun hashOf(
            family: PeerFamily,
            port: Int,
            hi: Long,
            lo: Long,
            scope: Int,
        ): Int {
            var h = family.ordinal
            h = 31 * h + port
            h = 31 * h + (hi xor (hi ushr Int.SIZE_BITS)).toInt()
            h = 31 * h + (lo xor (lo ushr Int.SIZE_BITS)).toInt()
            h = 31 * h + scope
            return h xor (h ushr 16)
        }
    }
}

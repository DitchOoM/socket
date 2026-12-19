package com.ditchoom.io.datagram

import com.ditchoom.io.ExperimentalIoApi
import kotlin.jvm.JvmInline

/** Absent-state raw encoding for [HopLimit] (the type is the contract; only `fold` reads it). */
@PublishedApi
internal const val HOP_LIMIT_UNKNOWN_RAW: Int = -1

/** Largest value of a TTL / Hop Limit octet. */
private const val HOP_LIMIT_MAX = 255

/**
 * A received TTL / hop limit (RFC 791 §3.1 TTL / RFC 8200 §3 Hop Limit), or [Unknown] when the platform cannot report it
 * (the §7.2 degradation policy: `DatagramCapabilities.hopLimitReceive` advertises availability). One type for every layer:
 * a link's slot and a received datagram carry the same value.
 *
 * Zero-alloc by construction: `@JvmInline` over the raw octet, stored as a bare `Int` field. Never use `HopLimit?` or put it
 * in a generic position: that boxes.
 */
@ExperimentalIoApi
@JvmInline
value class HopLimit private constructor(
    @PublishedApi internal val raw: Int,
) {
    /**
     * [known] with the hop limit (0..255) when the platform reported one, [unknown] otherwise: the one way out, exhaustive by
     * construction. Inline, so neither lambda is allocated.
     */
    inline fun <R> fold(
        known: (Int) -> R,
        unknown: () -> R,
    ): R = if (raw == HOP_LIMIT_UNKNOWN_RAW) unknown() else known(raw)

    override fun toString(): String = fold({ "HopLimit($it)" }, { "HopLimit.Unknown" })

    companion object {
        /** The platform did not report a hop limit: the §7.2 typed absent state. */
        val Unknown: HopLimit = HopLimit(HOP_LIMIT_UNKNOWN_RAW)

        /** A reported hop limit; [value] must be a valid octet (0..255). */
        fun of(value: Int): HopLimit {
            require(value in 0..HOP_LIMIT_MAX) { "hop limit must be 0..255: $value" }
            return HopLimit(value)
        }
    }
}

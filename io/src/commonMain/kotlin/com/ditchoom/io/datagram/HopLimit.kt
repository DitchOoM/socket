package com.ditchoom.io.datagram

import kotlin.jvm.JvmInline

/** Read-side absent-state raw encoding for [HopLimit] (kept private; the type is the contract). */
private const val HOP_LIMIT_UNKNOWN_RAW = -1

/** Largest value of a TTL / Hop Limit octet. */
private const val HOP_LIMIT_MAX = 255

/**
 * A received TTL / hop limit (RFC 791 §3.1 TTL / RFC 8200 §3 Hop Limit), or the typed absent state
 * [Unknown] when the platform cannot report it (the §7.2 degradation policy — availability is
 * advertised by [DatagramCapabilities.hopLimitReceive]).
 *
 * Zero-alloc by construction: `@JvmInline` over the raw octet, stored as a bare `Int` field in
 * [ReceivedDatagram]. Never use `HopLimit?` or put it in a generic position — that boxes.
 */
@JvmInline
value class HopLimit private constructor(
    private val raw: Int,
) {
    /** Whether the platform reported a hop limit for this datagram. */
    val isKnown: Boolean get() = raw != HOP_LIMIT_UNKNOWN_RAW

    /** The reported hop limit (0..255). @throws IllegalStateException when [isKnown] is false. */
    val value: Int
        get() {
            check(isKnown) { "hop limit was not reported by the platform" }
            return raw
        }

        companion object {
        /** The platform did not report a hop limit — the §7.2 typed absent state. */
        val Unknown: HopLimit = HopLimit(HOP_LIMIT_UNKNOWN_RAW)

        /** A reported hop limit; [value] must be a valid octet (0..255). */
        fun of(value: Int): HopLimit {
            require(value in 0..HOP_LIMIT_MAX) { "hop limit must be 0..255: $value" }
            return HopLimit(value)
        }
    }
}

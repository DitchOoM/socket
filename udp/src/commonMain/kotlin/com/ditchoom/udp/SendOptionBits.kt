package com.ditchoom.udp

import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.Dscp
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.SourceAddress

/** [codeOr]'s "none requested" answer: outside the 0..63 codepoints. */
internal const val NO_DSCP = -1

// The engines hand these to a syscall that takes an int; the typed options end here, at the platform boundary.

/** The DiffServ codepoint, or [osDefault] (a value outside 0..63 the caller tests for) when none is requested. */
@ExperimentalDatagramApi
internal fun Dscp.codeOr(osDefault: Int): Int =
    when (this) {
        Dscp.OsDefault -> osDefault
        is Dscp.Code -> value
    }

/** The TTL / hop limit, or [osDefault] (a value outside 0..255 the caller tests for) when none is requested. */
@ExperimentalDatagramApi
internal fun HopLimitPreference.hopsOr(osDefault: Int): Int =
    when (this) {
        HopLimitPreference.OsDefault -> osDefault
        is HopLimitPreference.Hops -> value
    }

/** The pinned source address, or [osRouting] when OS routing chooses. */
@ExperimentalDatagramApi
internal inline fun <R> SourceAddress.fold(
    osRouting: () -> R,
    from: (com.ditchoom.address.SocketAddress) -> R,
): R =
    when (this) {
        SourceAddress.Os -> osRouting()
        is SourceAddress.From -> from(address)
    }

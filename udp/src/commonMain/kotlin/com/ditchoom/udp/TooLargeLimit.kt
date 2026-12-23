@file:OptIn(InternalIoApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.transport.ExperimentalDatagramApi

/**
 * The limit a too-large refusal may name, in bytes, or zero when it is not known.
 *
 * A datagram over what any UDP socket carries is refused before the system is asked (and says so by that number). The system's own
 * "message too long" after that has three causes: the path's MTU with the don't-fragment bit set, a send buffer smaller than the
 * datagram, or a path that shrank after the link opened. Only the first has a limit worth naming, and only as the system tells it
 * *now* ([path], read at the refusal): the number read when the link opened may be the interface of a network the link has left.
 * With fragmentation allowed the MTU is no limit at all, so the refusal says that the limit is unknown.
 */
internal fun refusedLimitBytes(
    fragmentation: Fragmentation,
    attempted: Int,
    path: PayloadLimit,
): Int =
    when (fragmentation) {
        Fragmentation.Allowed -> 0
        Fragmentation.Forbidden ->
            path.fold(
                known = { limit -> if (attempted > limit.inWholeBytes) limit.inWholeBytes.toInt() else 0 },
                unknown = { 0 },
            )
    }

/** This limit, stepped down to [fresh] when the system now says a smaller one: a link's limit only falls within one path epoch. */
internal fun PayloadLimit.steppedDownTo(fresh: PayloadLimit): PayloadLimit =
    fresh.fold(
        known = { now -> fold(known = { held -> if (now.inWholeBytes < held.inWholeBytes) fresh else this }, unknown = { fresh }) },
        unknown = { this },
    )

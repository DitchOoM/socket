@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily

private const val IPV4_UDP_HEADER = 28
private const val IPV6_UDP_HEADER = 48
private const val MAX_UDP_PAYLOAD = 65_507

/** The UDP payload an interface of [mtu] bytes carries for a socket of [family]: less the IP and UDP headers; unknown when no MTU is known. */
internal fun payloadLimitOfMtu(
    family: PeerFamily,
    mtu: Int,
): PayloadLimit {
    val header = if (family == PeerFamily.V6) IPV6_UDP_HEADER else IPV4_UDP_HEADER
    return if (mtu > header) PayloadLimit.of(minOf(mtu - header, MAX_UDP_PAYLOAD)) else PayloadLimit.Unknown
}

/**
 * A link's payload limit, read from the system when it is first asked for and not when the link opens: most owners never ask (QUIC measures
 * its path itself), and the JDK takes milliseconds to answer, tens of them on a busy host, with the opening thread. One thread at a time.
 */
internal class LinkLimit {
    internal sealed interface Read {
        data object NotYet : Read

        class Done(
            val limit: PayloadLimit,
        ) : Read
    }

    internal var read: Read = Read.NotYet
        private set

    inline fun orRead(system: () -> PayloadLimit): PayloadLimit {
        val seen = read
        if (seen is Read.Done) return seen.limit
        return system().also(::keep)
    }

    internal fun keep(limit: PayloadLimit) {
        read = Read.Done(limit)
    }

    /** The system has just said [now]: the limit only falls within one path. */
    fun fallTo(now: PayloadLimit) {
        val seen = read
        read = Read.Done(if (seen is Read.Done) seen.limit.steppedDownTo(now) else now)
    }

    /** Another socket, another path: what was read is of the old one. */
    fun forget() {
        read = Read.NotYet
    }
}

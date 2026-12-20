package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Value

/**
 * Which senders a claim covers, besides its first bytes. The first byte alone settles nearly every datagram; the one place it
 * cannot is RFC 9443 §3's: TURN ChannelData and a QUIC short header both start with 64 to 79, and only the SOURCE tells them
 * apart (ChannelData comes from a relay we allocated on). A claim states that as [Only] or [AnyExcept], so two claims over the
 * same first byte are disjoint exactly when no sender is in both, and the check at open can say so.
 */
sealed interface ClaimSources {
    /** Whether a datagram from [from] is in this claim. Allocates nothing. */
    fun admits(from: SocketAddress): Boolean

    /** Any sender. */
    data object Anyone : ClaimSources {
        override fun admits(from: SocketAddress): Boolean = true
    }

    /** Only datagrams from one of [addresses]: the relays a TURN claim covers. */
    @Value
    class Only(
        val addresses: Set<SocketAddress>,
    ) : ClaimSources {
        override fun admits(from: SocketAddress): Boolean = from in addresses
    }

    /** Every sender but [addresses]: QUIC on a port that also relays, which leaves the relays' datagrams to TURN. */
    @Value
    class AnyExcept(
        val addresses: Set<SocketAddress>,
    ) : ClaimSources {
        override fun admits(from: SocketAddress): Boolean = from !in addresses
    }

    /** Whether some sender is in both this and [other]: two claims over a shared first byte may not both admit one datagram. */
    fun overlaps(other: ClaimSources): Boolean =
        when (this) {
            Anyone -> other.hasSenders()
            is Only ->
                when (other) {
                    Anyone -> addresses.isNotEmpty()
                    is Only -> addresses.any { it in other.addresses }
                    is AnyExcept -> addresses.any { it !in other.addresses }
                }
            is AnyExcept ->
                when (other) {
                    Anyone -> true
                    is Only -> other.addresses.any { it !in addresses }
                    is AnyExcept -> true
                }
        }

    private fun hasSenders(): Boolean =
        when (this) {
            Anyone -> true
            is Only -> addresses.isNotEmpty()
            is AnyExcept -> true
        }
}

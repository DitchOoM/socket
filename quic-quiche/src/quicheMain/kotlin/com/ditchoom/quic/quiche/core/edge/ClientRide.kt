package com.ditchoom.quic.quiche.core.edge

/** What a client connection's datagrams ride: chosen once per platform, or lent by the caller. */
internal sealed interface ClientRide {
    /** A link of the loop's stack, bound to the address the route to the peer leaves from. */
    data object OwnSocket : ClientRide

    /**
     * A link of the loop's stack that follows the device's paths by itself (Network.framework on Apple, which brings up the radio it
     * needs): it names no address of its own, so no route to the peer is probed first.
     */
    data object PathFollowing : ClientRide

    /**
     * A channel the caller bound and keeps, shared with whatever else runs on its port: the connection never closes it,
     * never moves off it, and never follows the network itself.
     */
    class Lent(
        val channel: LentChannel,
    ) : ClientRide

    /** A link the caller made and keeps: the loop reads and writes it itself. It is never closed, never left, and never follows the network. */
    class Given(
        val link: GivenLink,
    ) : ClientRide
}

/** Network.framework's path following on Apple's Kotlin/Native targets; the route's own address everywhere else. */
internal expect val clientRideOfThisPlatform: ClientRide

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi

/**
 * Whether a router on the way may cut a datagram: the don't-fragment bit of IPv4. Routers never cut IPv6; there it is the sender that does
 * not cut either. Closed.
 */
enum class Fragmentation {
    /** The system's own way: a datagram larger than the path takes may be cut. */
    Allowed,

    /** It may not be cut: a datagram larger than the path takes is refused, or lost on the way. */
    Forbidden,
}

/** What a link's socket was set to for a datagram that asks for nothing itself ([LinkFacts.Fragmentation]). Closed. */
@InternalIoApi
enum class LinkFragmentation {
    /**
     * The link cannot find out: a JDK channel on a runtime without the `IP_DONTFRAGMENT` option (it came with JDK 19), where the system
     * decides.
     */
    Unsaid,
    Allowed,
    Forbidden,
}

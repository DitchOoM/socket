package com.ditchoom.quic.quiche.core.udp

/** A platform exception the core has no name for, held where a failure needs it: required, never absent. */
internal class Thrown(
    val throwable: Throwable,
)

/** What a closed carrying socket is held as when a report of its network finds it so: the loop's, with nothing the platform threw. */
internal class CarryingSocketClosed : Throwable()

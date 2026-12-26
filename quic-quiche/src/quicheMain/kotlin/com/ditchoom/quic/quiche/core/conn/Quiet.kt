package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.life.LONG_QUIET_NANOS
import com.ditchoom.quic.quiche.core.life.passedIn

/**
 * Inside: a datagram arrived at [now]. One that closed quiche after a long quiet ends no quiet: it is the stateless reset of a peer that had
 * already given this connection up.
 */
internal fun ConnParts.heard(now: Nanos) {
    val quiet = network.quietNanos(now)
    // Asked of every datagram, so it allocates nothing: our own idle timeout is known, the peer's is read from quiche's parameters (which allocates).
    if ((quiet >= LONG_QUIET_NANOS || network.idle.passedIn(quiet)) && life.quicheClosed()) return
    network.heard(now)
}

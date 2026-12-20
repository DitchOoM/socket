package com.ditchoom.quic.tuning

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import com.ditchoom.outcome.Value

/**
 * How the handshake retransmits before it is confirmed. A probe timeout (PTO) re-sends the handshake flight when no
 * acknowledgement arrived in time.
 */
sealed interface HandshakePacing {
    /** RFC 9002: a 333 ms initial RTT and the sample-derived PTO, doubled per expiry, with no ceiling. */
    data object Rfc9002 : HandshakePacing

    /**
     * The first PTO follows [prior], never below [floor]; every PTO interval is capped by a ceiling that starts at
     * `max(floor, 3 × prior)` and grows 3× per PTO expiry until the handshake is confirmed. quiche's own smaller PTO
     * always wins, so the cap only shortens a wait an inflated first RTT sample would lengthen.
     */
    @Value
    class Adaptive(
        val prior: RttPrior = RttPrior.FromLink,
        val floor: Duration = 25.milliseconds,
    ) : HandshakePacing
}

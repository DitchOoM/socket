package com.ditchoom.socket.quic.tuning

import com.ditchoom.socket.quic.LinkClass
import kotlin.time.Duration

/** The round-trip time assumed before the first sample. */
sealed interface RttPrior {
    /** The prior of the link class of the default network at connect; a server uses RFC 9002's 333 ms. */
    data object FromLink : RttPrior

    /** The prior of [link], whatever the network monitor reports. */
    data class OfLink(
        val link: LinkClass,
    ) : RttPrior

    /** A path RTT the caller knows, such as the last connection's to the same peer. */
    data class Known(
        val rtt: Duration,
    ) : RttPrior
}

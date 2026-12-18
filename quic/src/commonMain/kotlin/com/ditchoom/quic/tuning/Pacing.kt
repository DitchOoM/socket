package com.ditchoom.quic.tuning

/**
 * Send pacing. Pacing is always on: the library never sends a connection's packets in unpaced bursts by choice, so there is
 * no way to turn it off. Exhaustive: `when` requires handling all cases.
 *
 * quiche paces only under [CongestionControl.Bbr2], from its bandwidth model. [CongestionControl.Cubic] and
 * [CongestionControl.Reno] send as soon as their window allows, with either case here.
 */
sealed interface Pacing {
    /** The pacing rate is whatever the congestion controller works out, with no cap of ours. The default. */
    data object Automatic : Pacing

    /**
     * The same automatic pacing, never faster than [maxBytesPerSec]. A cap, not a target: the controller still paces
     * below it. Applies to [CongestionControl.Bbr2] only; Cubic and Reno do not pace, so they ignore it.
     */
    data class Limited(
        /** Maximum send rate in bytes per second. */
        val maxBytesPerSec: Long,
    ) : Pacing {
        init {
            require(maxBytesPerSec > 0) { "maxBytesPerSec must be positive" }
        }
    }
}

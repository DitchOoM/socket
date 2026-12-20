package com.ditchoom.quic.tuning

import com.ditchoom.outcome.Value
import com.ditchoom.quic.InvalidQuicOption
import com.ditchoom.quic.InvalidQuicOptionException

/** The congestion window a connection starts with. */
sealed interface InitialCongestionWindow {
    /** The QUIC engine's own initial window. */
    data object EngineDefault : InitialCongestionWindow

    /** A window of [packets] full-sized packets. [packets] is positive. */
    @Value
    class Packets(
        val packets: Long,
    ) : InitialCongestionWindow {
        init {
            if (packets <= 0) throw InvalidQuicOptionException(InvalidQuicOption.InitialCongestionWindowNotPositive(packets))
        }
    }
}

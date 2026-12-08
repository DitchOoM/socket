package com.ditchoom.socket.quic.tuning

import com.ditchoom.socket.quic.InvalidQuicOption
import com.ditchoom.socket.quic.InvalidQuicOptionException

/** The congestion window a connection starts with. */
sealed interface InitialCongestionWindow {
    /** The QUIC engine's own initial window. */
    data object EngineDefault : InitialCongestionWindow

    /** A window of [packets] full-sized packets. [packets] is positive. */
    data class Packets(
        val packets: Long,
    ) : InitialCongestionWindow {
        init {
            if (packets <= 0) throw InvalidQuicOptionException(InvalidQuicOption.InitialCongestionWindowNotPositive(packets))
        }
    }
}

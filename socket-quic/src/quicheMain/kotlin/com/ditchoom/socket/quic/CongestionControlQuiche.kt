package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.tuning.CongestionControl

/** Maps the public sealed [CongestionControl] to quiche's C enum value (quiche backend only). */
internal val CongestionControl.quicheValue: Int
    get() =
        when (this) {
            is CongestionControl.Reno -> 0
            is CongestionControl.Cubic -> 1
            is CongestionControl.Bbr2 -> 4
        }

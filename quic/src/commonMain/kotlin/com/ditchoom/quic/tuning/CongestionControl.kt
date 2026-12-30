package com.ditchoom.quic.tuning

import com.ditchoom.outcome.Value

/** Congestion control algorithm selection. Exhaustive — `when` requires handling all cases. */
sealed interface CongestionControl {
    data object Reno : CongestionControl

    @Value
    class Cubic(
        val slowStart: SlowStart = SlowStart.LeavesEarly,
    ) : CongestionControl

    data object Bbr2 : CongestionControl
}

/** When [CongestionControl.Cubic] stops doubling its window and starts growing it slowly. */
enum class SlowStart {
    /** Before anything is lost, once the round trips grow: HyStart++ (RFC 9406). */
    LeavesEarly,

    /** At the first loss. */
    UntilLoss,
}

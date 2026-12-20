package com.ditchoom.quic

import com.ditchoom.quic.tuning.InitialCongestionWindow
import kotlin.time.Duration
import com.ditchoom.outcome.Value

/** A [QuicOptions] value that cannot be built, and why. */
sealed interface InvalidQuicOption {
    /** An [IdleTimeout.After] of [duration], which is not positive; [IdleTimeout.Never] is the unbounded timeout. */
    @Value
    class IdleTimeoutNotPositive(
        val duration: Duration,
    ) : InvalidQuicOption

    /** A [KeepAlivePolicy.Every] of [interval], which is not positive; [KeepAlivePolicy.Off] is no keepalive. */
    @Value
    class KeepAliveNotPositive(
        val interval: Duration,
    ) : InvalidQuicOption

    /** A keepalive [interval] no shorter than the [idleTimeout] it is meant to beat: the connection idles out first. */
    @Value
    class KeepAliveNotBelowIdleTimeout(
        val interval: Duration,
        val idleTimeout: Duration,
    ) : InvalidQuicOption

    /** An [InitialCongestionWindow.Packets] of [packets], which is not positive. */
    @Value
    class InitialCongestionWindowNotPositive(
        val packets: Long,
    ) : InvalidQuicOption
}

/** A [QuicOptions] value refused at construction for [reason]. */
class InvalidQuicOptionException(
    val reason: InvalidQuicOption,
) : IllegalArgumentException(reason.toString())

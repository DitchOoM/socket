package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.tuning.InitialCongestionWindow
import kotlin.time.Duration

/** A [QuicOptions] value that cannot be built, and why. */
sealed interface InvalidQuicOption {
    /** An [IdleTimeout.After] of [duration], which is not positive; [IdleTimeout.Never] is the unbounded timeout. */
    data class IdleTimeoutNotPositive(
        val duration: Duration,
    ) : InvalidQuicOption

    /** A [KeepAlivePolicy.Every] of [interval], which is not positive; [KeepAlivePolicy.Off] is no keepalive. */
    data class KeepAliveNotPositive(
        val interval: Duration,
    ) : InvalidQuicOption

    /** A keepalive [interval] no shorter than the [idleTimeout] it is meant to beat: the connection idles out first. */
    data class KeepAliveNotBelowIdleTimeout(
        val interval: Duration,
        val idleTimeout: Duration,
    ) : InvalidQuicOption

    /** An [InitialCongestionWindow.Packets] of [packets], which is not positive. */
    data class InitialCongestionWindowNotPositive(
        val packets: Long,
    ) : InvalidQuicOption

    /** No application protocol offered; QUIC requires ALPN (RFC 9001 §8.1). */
    data object NoApplicationProtocol : InvalidQuicOption
}

/** A [QuicOptions] value refused at construction for [reason]. */
class InvalidQuicOptionException(
    val reason: InvalidQuicOption,
) : IllegalArgumentException(reason.toString())

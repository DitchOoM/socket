package com.ditchoom.transport.network

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.MovesIntoVpn
import com.ditchoom.transport.TransportConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * When a connection that can move, and that a VPN came up beside, goes on inside it ([AroundVpn.Never][com.ditchoom.address.AroundVpn.Never]). Until
 * then it goes on where it is, and nothing new begins there; a VPN that leads nowhere changes nothing. Of a connection that may go around a VPN,
 * and of a change of network without one, it says nothing.
 */
sealed interface IntoVpn : MovesIntoVpn {
    /**
     * When the way in the VPN is clearly better ([isBetter]), or the one it is on stops answering. The default: a connection that works is not
     * disturbed for a way that is no better.
     */
    data object WhenBetter : IntoVpn

    /** As soon as a way in the VPN answers, however slow it is: for an app that wants all it sends in there. */
    data object OnceItAnswers : IntoVpn

    companion object {
        /**
         * Whether a way with a round trip of [there] is better than the one that carries, whose round trip is [here]: a quarter shorter at least, and
         * at least 10 ms. One answer varies by less than that on a way that is no better, and each move costs a new congestion window.
         */
        @InternalSocketApi
        fun isBetter(
            there: Duration,
            here: Duration,
        ): Boolean = there <= here * 3 / 4 && here - there >= LEAST_GAIN

        private val LEAST_GAIN = 10.milliseconds
    }
}

/**
 * This configuration's connections moving into a VPN that comes up beside them [into] says when; [IntoVpn.WhenBetter] by default.
 *
 * ```kotlin
 * val config = TransportConfig.Default.withIntoVpn(IntoVpn.OnceItAnswers)
 * ```
 *
 * It is QUIC's, and of all that runs over it: a TCP connection cannot move, and finishes where it is.
 */
fun TransportConfig.withIntoVpn(into: IntoVpn): TransportConfig = withMovesIntoVpn(into)

/** What [withIntoVpn] chose, else the default. */
@InternalSocketApi
fun TransportConfig.intoVpn(): IntoVpn =
    when (val chosen = movesIntoVpn) {
        is IntoVpn -> chosen
        else -> IntoVpn.WhenBetter
    }

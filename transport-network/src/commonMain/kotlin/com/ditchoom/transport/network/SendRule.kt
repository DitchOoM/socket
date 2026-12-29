package com.ditchoom.transport.network

import com.ditchoom.network.NetworkState
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.flow.StateFlow

/** Whether a socket may send now. */
@InternalSocketApi
enum class Sends {
    Go,

    /** It is on a network beside a VPN, and may not go around one: what it would send is dropped, and it may send again once the VPN is off. */
    Held,
}

/**
 * Whether a socket goes on sending ([AllowedRoutes.sendsOn]). A VPN can come up while a socket on a network below it lives, and the system
 * leaves that socket where it is. Asked before each send, by one thread at a time; it allocates only when the device's networks changed.
 */
@InternalSocketApi
sealed interface SendRule {
    fun now(): Sends

    /** The system routes the socket, or it may go around a VPN. */
    data object Always : SendRule {
        override fun now(): Sends = Sends.Go
    }

    /** The socket was put on a network, and may not go around a VPN. */
    class BesideNoVpn internal constructor(
        private val device: StateFlow<NetworkState>,
        private val judge: (NetworkState) -> Sends,
    ) : SendRule {
        private var judged: NetworkState = device.value
        private var answer: Sends = judge(judged)

        override fun now(): Sends {
            val state = device.value
            if (state !== judged) {
                answer = judge(state)
                judged = state
            }
            return answer
        }
    }
}

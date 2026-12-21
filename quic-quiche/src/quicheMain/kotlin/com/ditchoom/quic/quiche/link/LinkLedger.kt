package com.ditchoom.quic.quiche.link

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The sockets one endpoint (a client connect with the candidates it raced, or a listener) opened through its link io and has
 * not closed: counted as each opens and as each is closed, the one place that says a closed socket's descriptor is gone. A
 * caller that needs it gone awaits [sockets] (`first { it == 0 }`), and waits out no clock. A socket whose connection ended
 * is closed on its loop's next pass, after the connection's own close returned; this is how that close is told. The
 * endpoint's own, so another endpoint's sockets never move it. A count moves once per socket, never per packet.
 */
internal class LinkLedger {
    private val open = MutableStateFlow(0)

    /** Sockets open, as a state a caller can await. */
    val sockets: StateFlow<Int> = open.asStateFlow()

    fun opened() {
        open.update { it + 1 }
    }

    fun closed() {
        open.update { it - 1 }
    }
}

package com.ditchoom.socket.http3

/** What [Http3Connection.connectWebTransport] answered. */
sealed interface WebTransportConnect {
    /** No session was opened, for [refusal]; nothing was sent. */
    data class Refused(
        val refusal: WebTransportRefusal,
    ) : WebTransportConnect {
        override fun toString(): String = "Refused($refusal)"
    }
}

/** Why no WebTransport session was opened. */
sealed interface WebTransportRefusal {
    /** This release carries HTTP/3 without WebTransport: neither role advertises or opens WebTransport sessions. */
    data object NotInThisRelease : WebTransportRefusal
}

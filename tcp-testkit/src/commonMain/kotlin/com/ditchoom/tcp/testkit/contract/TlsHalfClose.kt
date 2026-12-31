package com.ditchoom.tcp.testkit.contract

import com.ditchoom.outcome.HalfCloseNotOnTheWire

/**
 * Whether a TLS client's `closeWrite` puts our end on the wire on a platform: close_notify, then a FIN, with reads staying open.
 * It is a fact of the platform the engine runs on, measured, and the one thing [TcpTlsHalfCloseContract] is told rather than guesses.
 */
enum class TlsHalfClose {
    /** `closeWrite` ends our direction on the wire (the JVM, Android, Node, Linux). */
    OnTheWire,

    /**
     * Network.framework under TLS: the final send completes and puts nothing on the wire, neither close_notify nor a FIN. `closeWrite`
     * answers [com.ditchoom.outcome.HalfCloseNotOnTheWire] and our direction stays open until the connection ends.
     */
    NotOnTheWire,
}

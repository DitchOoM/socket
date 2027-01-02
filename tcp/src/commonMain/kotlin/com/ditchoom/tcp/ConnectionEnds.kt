package com.ditchoom.tcp

import com.ditchoom.outcome.Value

/**
 * Both ends of a [TcpConnection], as the system told them when it was made: known for the whole life of the connection, so there is no
 * "not open yet" and no "gone" to ask about. An end the system did not tell is [ConnectionPort.Unknown].
 */
@Value
class ConnectionEnds(
    /** The port this side is bound to. */
    val local: ConnectionPort,
    /** The port of the peer. */
    val remote: ConnectionPort,
) {
    override fun toString(): String = "ConnectionEnds($local -> $remote)"

    companion object {
        /** An engine that cannot say either end (a serial line, a pipe): nothing is guessed. */
        val NotTold = ConnectionEnds(ConnectionPort.Unknown, ConnectionPort.Unknown)
    }
}

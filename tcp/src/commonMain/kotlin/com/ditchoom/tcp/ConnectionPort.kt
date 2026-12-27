package com.ditchoom.tcp

import com.ditchoom.address.Port
import com.ditchoom.outcome.Value

/** The port one side of a [TcpConnection] has, as the system tells it at the time it is asked. */
sealed interface ConnectionPort {
    /** The side has [port]. */
    @Value
    class Known(
        val port: Port,
    ) : ConnectionPort {
        override fun toString(): String = port.toString()
    }

    /** The system tells none: the connection is not open yet, or not any more, or the peer was gone before it was asked. */
    data object Unknown : ConnectionPort
}

/** The port a platform told as [number]: 0 or less is its way to tell none. */
internal fun connectionPortOf(number: Int): ConnectionPort =
    if (number in Port.MIN..Port.MAX) ConnectionPort.Known(Port(number)) else ConnectionPort.Unknown

/** The number a fact names the port by: 0 where the system told none. */
internal fun ConnectionPort.numberInFacts(): Int =
    when (this) {
        is ConnectionPort.Known -> port.number
        ConnectionPort.Unknown -> 0
    }

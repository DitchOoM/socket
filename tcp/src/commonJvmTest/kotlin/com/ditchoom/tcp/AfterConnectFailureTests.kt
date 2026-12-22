package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.afterConnectFailure
import com.ditchoom.transport.TransportFailure
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * macOS answers EINVAL ("Invalid argument") to an option set on a connection the peer reset right after the connect. That is not a
 * route that prohibits the destination, which only the connect call itself can mean.
 */
class AfterConnectFailureTests {
    @Test
    fun anInvalidArgumentAfterTheConnectIsNotARouteThatProhibitsTheDestination() {
        val failure = afterConnectFailure(IOException("Invalid argument")).failure
        assertTrue(failure !is TransportFailure.Connect, "answered $failure")
    }
}

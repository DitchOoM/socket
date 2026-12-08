package com.ditchoom.socket.testsuite.quic

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.connectQuic
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A connect on the runtime this suite runs on reaches the network and answers a value, with or without the network
 * harness: on the Android unit-test JVM, too, whose framework is android.jar's stubs.
 */
class ConnectAnswersOnThisRuntimeTests {
    @Test
    fun aConnectToAPortNothingServesAnswersAValue() =
        runQuicTest(timeout = 30.seconds) {
            val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol("test")), verifyPeer = false)
            // Port 9 (discard) answers no QUIC: the connect ends typed, as a refusal or a failure, never by throwing.
            connectQuic("127.0.0.1", DISCARD_PORT, options, timeout = 2.seconds) { }
        }

    private companion object {
        const val DISCARD_PORT = 9
    }
}

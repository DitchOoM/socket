package com.ditchoom.testsuite.quic

import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.connect
import com.ditchoom.quic.quiche.Quiche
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
            val options = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped)
            // Port 9 (discard) answers no QUIC: the connect ends typed, as a refusal or a failure, never by throwing.
            QuicConnection.connect(Quiche, "127.0.0.1", DISCARD_PORT, TEST_ALPN, options, within(2.seconds)) { }
        }

    private companion object {
        const val DISCARD_PORT = 9
    }
}

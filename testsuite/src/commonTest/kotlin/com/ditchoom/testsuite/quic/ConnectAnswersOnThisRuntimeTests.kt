package com.ditchoom.testsuite.quic

import com.ditchoom.address.Dial
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.QuicCertificateCheck
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A connect on the runtime this suite runs on reaches the network and answers a value, with or without the network
 * harness: on the Android unit-test JVM, too, whose framework is android.jar's stubs.
 */
class ConnectAnswersOnThisRuntimeTests {
    @Test
    fun aConnectToAPortNothingServesAnswersAValue() =
        runQuicTest(timeout = 30.seconds) {
            val options = QuicClientOptions.Default.withCertificateCheck(QuicCertificateCheck.Skipped)
            // Port 9 (discard) answers no QUIC: the connect ends typed, as a refusal or a failure, never by throwing.
            connectQuic(Quiche, Dial("127.0.0.1", DISCARD_PORT), TEST_ALPN, options, within(BOUND)) { }
        }

    private companion object {
        const val DISCARD_PORT = 9

        /** Any bound answers a value, a connect that never reached the port included: the claim does not wait for the bound's end to be long. */
        val BOUND = 300.milliseconds
    }
}

package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end integration tests against real QUIC servers.
 *
 * A connect answers its outcome as a value: the block runs only once the connection is established.
 */
class QuicIntegrationTests {
    private val quicOptions = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))

    @Test
    fun connectionTimeout_onUnreachableHost() =
        recordedTest(timeout = 30.seconds) {
            withContext(Dispatchers.Default) {
                // A documentation address (RFC 5737) routes nowhere: the connect answers why it did not connect, as a value,
                // within its timeout, and the block never runs.
                var ran = false
                val connect =
                    connectQuicOnCore(Dial("192.0.2.1", 443), quicOptions, TransportConfig.Default.leaked(), 2.seconds) {
                        ran =
                            true
                    }
                assertIs<QuicConnect.NotConnected>(connect, "a connect to an unreachable host connected: $connect")
                assertFalse(ran, "the block ran for an unreachable host")
            }
        }
}

package com.ditchoom.socket.quic

import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.fail

/** JS has no QUIC: every entry point is refused with [QuicRefusal.Platform.NoQuic], typed, before anything opens. */
class JsQuicRefusalTests {
    private val tls = QuicTlsConfig(certChainPath = "unused", privKeyPath = "unused")
    private val local = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress("127.0.0.1", IpFamily.V4), 4433)), "localhost")

    @Test
    fun aConnectIsRefusedAsAValue() =
        recordedTest {
            val why = QuicConnection.connect(local, Alpn("test")).fold({ fail("connected on JS") }, { it })
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(why).refusal)
        }

    @Test
    fun aConnectBlockThatWasRefusedNeverRuns() =
        recordedTest {
            var ran = false
            val why = QuicConnection.connect("localhost", 4433, Alpn("test")) { ran = true }.fold({ fail("connected on JS") }, { it })
            assertFalse(ran)
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(why).refusal)
        }

    @Test
    fun aBindIsRefusedAsAValue() =
        recordedTest {
            val why = QuicListener.bind(0, Alpn("test"), tls).fold({ fail("bound on JS") }, { it })
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(why).refusal)
        }
}

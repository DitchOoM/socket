@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicPeer
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRejected
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.quic.fold
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.ResolvedAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.fail

/** JS has no QUIC: every entry point is refused with [QuicRefusal.Platform.NoQuic], typed, before anything opens. */
class JsQuicRefusalTests {
    private val tls = QuicTlsConfig(certChainPath = "unused", privKeyPath = "unused")
    private val local = QuicPeer.Candidates(listOf(QuicCandidate(ResolvedAddress("127.0.0.1", IpFamily.V4), 4433)), "localhost")

    @Test
    fun aConnectIsRefusedAsAValue() =
        recordedTest {
            val why = QuicConnection.connect(Quiche, local, Alpn("test")) { }.fold({ fail("connected on JS") }, { it })
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(why).refusal)
        }

    @Test
    fun aConnectBlockThatWasRefusedNeverRuns() =
        recordedTest {
            var ran = false
            val why =
                QuicConnection
                    .connect(
                        Quiche,
                        "localhost",
                        4433,
                        Alpn("test"),
                    ) { ran = true }
                    .fold({ fail("connected on JS") }, { it })
            assertFalse(ran)
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(why).refusal)
        }

    @Test
    fun aBindIsRefusedAsAValue() =
        recordedTest {
            val why = QuicListener.bind(Quiche, 0, Alpn("test"), tls).fold({ fail("bound on JS") }, { it })
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(why).refusal)
        }
}

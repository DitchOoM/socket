@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRejected
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.fold
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OptionRefused
import com.ditchoom.transport.connectionScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.fail

/** JS has no QUIC: every entry point is refused with [QuicRefusal.Platform.NoQuic], typed, before anything opens. */
class JsQuicRefusalTests {
    private val tls = QuicTlsConfig.of(emptyIdentity())
    private val local = candidatesDial(listOf(SocketAddress(IpAddress("127.0.0.1"), Port(4433))), "localhost")

    @Test
    fun aConnectIsRefusedAsAValue() =
        recordedTest {
            val why = connectQuic(Quiche, local, Alpn("test")) { }.fold({ fail("connected on JS") }, { it })
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(assertIs<OptionRefused>(why).why).refusal)
        }

    @Test
    fun aConnectBlockThatWasRefusedNeverRuns() =
        recordedTest {
            var ran = false
            val why =
                connectQuic(
                    Quiche,
                    Dial("localhost", 4433),
                    Alpn("test"),
                ) { ran = true }
                    .fold({ fail("connected on JS") }, { it })
            assertFalse(ran)
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(assertIs<OptionRefused>(why).why).refusal)
        }

    @Test
    fun aBindIsRefusedAsAValue() =
        recordedTest {
            val why = connectionScope { bindQuic(Quiche, BindTo.Ephemeral, Alpn("test"), tls) }.fold({ fail("bound on JS") }, { it })
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, assertIs<QuicRejected>(assertIs<OptionRefused>(why).why).refusal)
        }
}

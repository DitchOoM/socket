@file:OptIn(InternalSocketApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ConnectPacing
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.launch
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The network answering the first address with port unreachable is a hint: the next address starts at once, where the race
 * would have waited the whole attempt delay (here the longest RFC 8305 allows, 2 s). The hint never fails the first attempt, which
 * is why a connect to one closed port still ends in its own timeout.
 */
class ClosedPortHintStartsTheNextAddressTests {
    private val alpn = Alpn("test")

    @Test
    fun aClosedFirstPortStartsTheListeningSecondAddressBeforeTheAttemptDelay() =
        recordedBlocking {
            val closed = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val delay = (ConnectPacing.Staggered.of(2.seconds) as ConnectPacing.Staggered.Made.Ok).pacing
            val config = TransportConfig.Default.withConnectPacing(delay).withConnectTimeout(30.seconds)
            connectionScope(config) {
                val listener =
                    bindQuic(Quiche, BindTo.Ephemeral, alpn, platformTlsConfig(), coreTestOptions).orReturn { fail("not bound: $it") }
                val serving = launch { listener.serve { awaitEnd() } }
                val loopback = IpAddress("127.0.0.1")
                val dial =
                    Dial.Endpoints(
                        SocketAddress(loopback, Port(closed)),
                        listOf(SocketAddress(loopback, listener.port)),
                        Host("localhost"),
                    )
                val started = TimeSource.Monotonic.markNow()
                val answer: Failure? = connectQuic(Quiche, dial, alpn, coreTestOptions).fold({ null }, { it })
                val took = started.elapsedNow()
                listener.closeAll()
                serving.join()
                assertTrue(answer == null, "the listening second address must connect: $answer")
                assertTrue(
                    took < 1500.milliseconds,
                    "the closed first port's hint starts the second address at once, not after the 2 s delay: $took",
                )
            }
        }
}

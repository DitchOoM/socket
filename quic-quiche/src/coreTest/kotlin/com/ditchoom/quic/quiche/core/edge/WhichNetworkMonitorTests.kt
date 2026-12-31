@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.io.Deadline
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.NetworkAtClose
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.network.withNetworkMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Which network monitor a QUIC connection watches, told by the network it says it was on as it ended. */
class WhichNetworkMonitorTests {
    private class On(
        val network: NetworkId.Link,
    ) : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(NetworkState.Routable(network, InternetAccess.Unobserved))

        override fun close() = Unit
    }

    private val configs = On(NetworkId.Link(NetworkKind.Wifi, 1L))

    private suspend fun withConnection(
        transport: TransportConfig,
        block: suspend (QuicConnection) -> Unit,
    ) = withCoreEchoServer(RealClock(RealTime.LoopbackSocket)) { server ->
        val connect = connectQuicOnCore(Dial("127.0.0.1", server.port), coreTestOptions, transport, 10.seconds)
        val connection = assertIs<QuicConnect.Connected<QuicConnection>>(connect).value
        try {
            block(connection)
        } finally {
            connection.close()
        }
    }

    private suspend fun networkOf(transport: TransportConfig): NetworkId? {
        var seen: NetworkId? = null
        withConnection(transport) { connection ->
            connection.close()
            seen =
                when (val network = assertIs<QuicConnectionLife.Ended>(connection.life()).network) {
                    is NetworkAtClose.Observed -> network.observation.state.networkId
                    else -> null
                }
        }
        return seen
    }

    @Test
    fun theConfigsMonitorIsWatchedAndAskedForOnceAConnect() =
        recordedBlocking {
            var asked = 0
            assertEquals<NetworkId?>(configs.network, networkOf(TransportConfig.Default.withNetworkMonitor { configs.also { asked++ } }))
            assertEquals(1, asked)
        }

    /** A hint is optional: a monitor the platform would not give costs the connection nothing but the hints. */
    @Test
    fun aMonitorThatCannotBeHadFailsNoConnect() =
        recordedBlocking {
            assertEquals(null, networkOf(TransportConfig.Default.withNetworkMonitor { throw IllegalStateException("no permission") }))
        }

    @Test
    fun aStreamsReadsAndWritesWaitAsTheConfigSays() =
        recordedBlocking {
            val transport = TransportConfig.Default.withReadPolicy(Deadline.Within(3.seconds)).withWritePolicy(Deadline.Within(4.seconds))
            withConnection(transport) { connection ->
                val stream = connection.open().getOrElse { throw AssertionError("no stream: $it") }
                assertEquals<Deadline>(Deadline.Within(3.seconds), stream.readPolicy)
                assertEquals<Deadline>(Deadline.Within(4.seconds), stream.writePolicy)
            }
            withConnection(TransportConfig.Default) { connection ->
                val stream = connection.open().getOrElse { throw AssertionError("no stream: $it") }
                assertEquals<Deadline>(Deadline.UntilClosed, stream.readPolicy)
                assertEquals<Deadline>(Deadline.UntilClosed, stream.writePolicy)
            }
        }
}

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.NetworkMonitorSource
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * One connection that moves fifty times keeps what it holds bounded: the server routes the ids of the paths it
 * follows and drops those the client retired, and the client holds the receive infos of its current and previous
 * address only.
 */
class CoreManyMovesTests {
    private class FakeMonitor : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(WIFI_BEFORE)

        override fun close() = Unit
    }

    /** The receive infos made and not yet freed through it. */
    private class CountingApi(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        private val made = AtomicInteger()

        fun live(): Int = made.get()

        override fun recvInfoNew(
            fromAddr: Long,
            fromAddrLen: Int,
            toAddr: Long,
            toAddrLen: Int,
        ): QuicheRecvInfo {
            made.incrementAndGet()
            return real.recvInfoNew(fromAddr, fromAddrLen, toAddr, toAddrLen)
        }

        override fun recvInfoFree(info: QuicheRecvInfo) {
            made.decrementAndGet()
            real.recvInfoFree(info)
        }
    }

    @Test
    fun fiftyMovesOnOneConnectionKeepTheServersRoutesAndTheClientsReceiveInfosBounded() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreManyMovesTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val monitor = FakeMonitor()
                    var source: RouteSource = RouteSource.Resolved("127.0.0.1")
                    val api = CountingApi(loadQuicheApi())
                    val client =
                        onIo {
                            coreConnect(
                                mismatch = MismatchResponse.Fail,
                                host = Host("127.0.0.1"),
                                port = server.port,
                                identity = Host("localhost"),
                                options =
                                    coreTestOptions
                                        .withNetworkMonitor(NetworkMonitorSource.Supplied(monitor))
                                        .withMigration(MigrationPolicy.Automatic),
                                factory = BufferFactory.Default,
                                api = api,
                                deadline = ConnectDeadline.after(10.seconds, realClock.clocks),
                                readPolicy = Deadline.Within(30.seconds),
                                writePolicy = Deadline.Within(30.seconds),
                                routeSource = { source },
                                // The loopback server stands for one over the monitor's networks.
                                reach = { PeerReach.OverANetwork },
                                loops = realClock.loops,
                            )
                        }
                    val warm = Random(0).nextBytes(500)
                    assertContentEquals(warm, echoOver(client.connection.openStream(), warm))
                    var mostRoutes = 0
                    var mostInfos = 0
                    for (move in 1..MOVES) {
                        // The route leaves from the wildcard: a socket bound there and connected to the peer is on loopback,
                        // so the connection says each move landed on 127.0.0.1, and the wildcard is another address every time.
                        source = RouteSource.Resolved("0.0.0.0")
                        monitor.state.value = if (move % 2 == 1) WIFI_AFTER else WIFI_BEFORE
                        awaitMove(client, move)
                        val payload = Random(move).nextBytes(1_000)
                        val echoed = withTimeout(10.seconds) { echoOver(client.connection.openStream(), payload) }
                        assertContentEquals(payload, echoed, "echo after move $move")
                        mostRoutes = maxOf(mostRoutes, server.parts.routes)
                        mostInfos = maxOf(mostInfos, api.live())
                    }
                    assertEquals(MOVES, migrated(client))
                    client.connection.close(QuicError.NoError)
                    assertTrue(mostRoutes <= MOST_ROUTES, "the server routed up to $mostRoutes ids over $MOVES moves")
                    assertTrue(mostInfos <= MOST_INFOS, "the client held up to $mostInfos receive infos over $MOVES moves")
                }
            }
        }

    private suspend fun migrated(client: CoreClient): Int = marks(client).count { it == "Migrated" }

    private suspend fun marks(client: CoreClient): List<String> {
        val recorded = ArrayList<TraceEvent>()
        client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
    }

    /** Waits for [move] to migrate; a move that does not, or a connection that ended, fails naming what it saw. */
    private suspend fun awaitMove(
        client: CoreClient,
        move: Int,
    ) {
        withTimeoutOrNull(10.seconds) {
            while (migrated(client) < move && client.connection.end() is EdgeEnd.Open) delay(10)
        }
        val marks = marks(client)
        assertTrue(
            marks.count { it == "Migrated" } >= move,
            "move $move did not migrate: connection ${endOf(client)}, path marks $marks",
        )
    }

    private fun endOf(client: CoreClient): String =
        when (val end = client.connection.end()) {
            is EdgeEnd.Open -> "open"
            is EdgeEnd.Ended -> "ended ${end.end}"
        }

    private companion object {
        const val MOVES = 50

        /** Its own id and the original, and the spare ids the peer may hold at once. */
        const val MOST_ROUTES = 12

        /** The current address and the previous. */
        const val MOST_INFOS = 4
        val BEFORE = NetworkId.Link(NetworkKind.Wifi, 518_801_772_557L)
        val AFTER = NetworkId.Link(NetworkKind.Wifi, 523_096_739_853L)
        val WIFI_BEFORE: NetworkState = NetworkState.Routable(BEFORE, InternetAccess.Observed.Confirmed)
        val WIFI_AFTER: NetworkState = NetworkState.Routable(AFTER, InternetAccess.Observed.Pending)
    }
}

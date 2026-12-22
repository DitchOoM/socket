@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.edge

import com.ditchoom.address.Dial
import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.testkit.net.NetworkEdge
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The probes: the system these tests run on still does at each edge what the catalogue says, with plain JDK sockets on the server's side. */
internal class SystemNetworkEdgeTests : NetworkEdgeContract() {
    override fun asking(ask: suspend (AskedNetwork) -> Unit): TestResult = runTestNoTimeSkipping(timeout = 30.seconds) { ask(System) }

    /** An edge added to the catalogue is asked here: one row a test, however the edge is spelled. */
    @Test
    fun everyEdgeHasItsRow() {
        val edges = NetworkEdge::class.java.permittedSubclasses.map { it.simpleName }
        val rows =
            NetworkEdgeContract::class.java.declaredMethods
                .filter { it.isAnnotationPresent(Test::class.java) }
                .map { it.name.lowercase() }
        assertEquals(edges.map { it.lowercase() }.toSet(), rows.toSet())
    }

    private object System : AskedNetwork {
        override val system: HostSystem =
            java.lang.System.getProperty("os.name").let {
                when {
                    it.startsWith("Windows") -> HostSystem.Windows
                    it.startsWith("Mac") -> HostSystem.MacOs
                    else -> HostSystem.Linux
                }
            }

        override suspend fun crowd(
            queue: Int,
            clients: Int,
        ): List<Dialled> =
            ServerSocket(0, queue, InetAddress.getByName(LOOPBACK)).use { listener ->
                coroutineScope {
                    val came = Channel<Pair<Dialled, () -> Unit>>(Channel.UNLIMITED)
                    val dials =
                        List(clients) {
                            launch {
                                val outcome = TcpConnection.connect(Dial(LOOPBACK, listener.localPort), CONFIG)
                                came.send(Dialled.of(outcome) to { outcome.fold({ it.abort() }, { }) })
                            }
                        }
                    val dialled = ArrayList<Dialled>()
                    // What a system ends, it ends within a round trip of loopback; a dial that has said nothing for this long waits.
                    while (dialled.size < clients) {
                        val (what, close) = withTimeoutOrNull(SILENCE) { came.receive() } ?: break
                        dialled += what
                        close()
                    }
                    dials.forEach { it.cancel() }
                    dialled + List(clients - dialled.size) { Dialled.Waiting }
                }
            }

        private const val LOOPBACK = "127.0.0.1"
        private val SILENCE = 500.milliseconds
        private val CONFIG = TransportConfig.Default.withConnectTimeout(20.seconds)
    }
}

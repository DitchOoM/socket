@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.edge

import com.ditchoom.address.Dial
import com.ditchoom.io.testkit.edge.HostSystem
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.testkit.net.NetworkEdge
import com.ditchoom.testkit.net.NetworkEdge.ClientsPastTheAcceptQueue.Does
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The probes: the system these tests run on does nothing at an edge that the catalogue does not say, with plain JDK sockets on the server's side. */
internal class SystemNetworkEdgeTests : NetworkEdgeContract() {
    override fun asking(ask: suspend (AskedNetwork) -> Unit): TestResult = runTestNoTimeSkipping(timeout = 30.seconds) { ask(System) }

    /**
     * How a dial ended is the system's; how many connected is not, and is recorded only. The queue bounds what the server can accept, not what a
     * client is told: macOS, and Linux too, may answer a whole burst's SYNs before a handshake takes its place in the queue. Those clients are
     * connected, and those past the queue are then reset (macOS) or left unknown to the server (Linux). A dial that nothing was heard of in time
     * says nothing about the system.
     */
    override fun crowded(
        does: Does,
        queue: Int,
        dialled: List<Dialled>,
        said: String,
    ) {
        println("EDGE clientsPastTheAcceptQueue $said")
        assertEquals(emptySet(), dialled.toSet() - setOf(Dialled.Connected, Dialled.Waiting, does.pastTheQueue()), said)
    }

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
                    val came = Channel<Dialled>(Channel.UNLIMITED)
                    // Held to the end: a client that leaves gives its place back on some systems.
                    val held = Channel<TcpConnection>(Channel.UNLIMITED)
                    val dials =
                        List(clients) {
                            launch {
                                val outcome =
                                    TcpConnection.connect(
                                        Dial(LOOPBACK, listener.localPort),
                                        ClientTls.Plaintext,
                                        config = CONFIG,
                                    )
                                outcome.fold({ held.send(it) }, { })
                                came.send(Dialled.of(outcome))
                            }
                        }
                    val dialled = ArrayList<Dialled>()
                    // What a system ends, it ends within a round trip of loopback; a dial that has said nothing for this long waits.
                    while (dialled.size < clients) {
                        dialled += withTimeoutOrNull(SILENCE) { came.receive() } ?: break
                    }
                    dials.forEach { it.cancel() }
                    dials.joinAll()
                    held.close()
                    for (connection in held) connection.abort()
                    dialled + List(clients - dialled.size) { Dialled.Waiting }
                }
            }

        private const val LOOPBACK = "127.0.0.1"
        private val SILENCE = 500.milliseconds
        private val CONFIG = TransportConfig.Default.withConnectTimeout(20.seconds)
    }
}

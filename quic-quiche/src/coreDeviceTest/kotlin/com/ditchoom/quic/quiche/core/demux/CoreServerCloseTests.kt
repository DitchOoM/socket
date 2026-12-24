package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.QuicheAccept
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.edge.ConnectionPhase
import com.ditchoom.quic.quiche.core.edge.CoreConnection
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Closing a server, and what one connection's failure does to the others. */
class CoreServerCloseTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    /** Client loops of this class's own, so connections it leaves ending never share a thread with another test's. */
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private companion object {
        /** A hang guard, finite for a close the flood would hold forever; it bounds nothing a test asserts. */
        val CLOSE_BOUND = 60.seconds
    }

    @Test
    fun closeDuringAFloodReturnsPromptlyEndsItsConnectionsAndStopsTheLoopThread() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val payload = Random(1).nextBytes(2_000)
                assertContentEquals(payload, echoOver(client.connection.openStream(), payload))

                val sent = AtomicLong()
                val flooding = Flood(server.port, sent)
                val flooder = thread(name = "core-server-flood") { flooding.run() }
                // Counted, not timed: the close starts once the flood has sent its first thousand datagrams, however
                // slowly the host ran the flooding thread.
                withTimeout(30.seconds) { while (sent.get() <= 1_000) delay(1.milliseconds) }

                // The flood stops only once close returned, so a close held behind it would never return: the bound turns
                // that hang into a failure, and only needs to be finite. Nothing reads how long the close took.
                val closing = async(Dispatchers.IO) { server.close() }
                try {
                    withTimeout(CLOSE_BOUND) { closing.await() }
                } finally {
                    flooding.stop()
                    flooder.join(5_000)
                }
                assertTrue(liveServerLoops() == 0, "the loop thread ended")
                val closed = withTimeout(5.seconds) { client.connection.state.first { it is ConnectionPhase.Closed } }
                assertIs<ConnectionPhase.Closed>(closed)
                assertEquals(0, server.parts.connections + liveServerLoops(), "no connection or thread is left")
            }
        }

    @Test
    fun closingAServerSendsConnectionCloseToItsClients() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val payload = Random(2).nextBytes(100)
                assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                server.close()
                // The peer is told, so it ends at once rather than when its idle timeout runs out (10 s here).
                val closed = withTimeout(3.seconds) { client.connection.state.first { it is ConnectionPhase.Closed } }
                val end = assertIs<ConnectionPhase.Closed>(closed).end
                assertIs<QuicConnectionEnd.ByASide>(
                    end,
                ).also { assertTrue(it !is QuicConnectionEnd.ByASide.ByLocal, "the peer closed: $it") }
            }
        }

    @Test
    fun closesThatRaceAllReturnOnceTheLoopHasStopped() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val closes = (0 until 4).map { async(Dispatchers.IO) { withTimeout(5.seconds) { server.close() } } }
                closes.awaitAll()
                assertEquals(0, liveServerLoops())
                client.connection.close(QuicError.NoError)
            }
        }

    @Test
    fun aServerThatWasClosedAcceptsNoMoreConnections() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                server.close()
                val outcome = runCatching { withTimeout(2.seconds) { connectCore(realClock, server.port, loops = loops) } }
                assertTrue(outcome.isFailure, "a connect to a closed server fails")
            }
        }

    @Test
    fun oneConnectionsPlantedFailureEndsOnlyThatConnection() = plantedFailureEndsOnlyThatConnection(OfferOrder.AsOffered)

    /** The server offers connections from its pool's lanes, so the doomed one may be offered second ([CoreServer.accept]). */
    @Test
    fun oneConnectionsPlantedFailureEndsOnlyThatConnectionWhicheverWasOfferedFirst() =
        plantedFailureEndsOnlyThatConnection(OfferOrder.Reversed)

    private fun plantedFailureEndsOnlyThatConnection(order: OfferOrder) =
        recordedBlocking {
            val api = PlantingApi(loadQuicheApi())
            val accepted = ConcurrentLinkedDeque<CoreConnection>()
            val keep: (CoreConnection) -> Unit =
                when (order) {
                    OfferOrder.AsOffered -> accepted::addLast
                    OfferOrder.Reversed -> accepted::addFirst
                }
            withCoreEchoServer(realClock, api = api, onAccepted = keep) { server ->
                val doomed = connectCore(realClock, server.port, loops = loops)
                val healthy = connectCore(realClock, server.port, loops = loops)
                val doomedStream = doomed.connection.openStream()
                val healthyStream = healthy.connection.openStream()
                val first = Random(3).nextBytes(300)
                assertContentEquals(first, echoOver(doomedStream, first))
                assertContentEquals(first, echoOver(healthyStream, first))
                assertEquals(2, accepted.size)

                api.plant(api.accepted.first())
                // The next datagram of the first connection makes quiche's receive throw inside the server.
                runCatching { echoOver(doomedStream, Random(4).nextBytes(300)) }

                // The server offers each connection from its own lane, so which one it offered first says nothing.
                val (doomedSide, ended) = withTimeout(5.seconds) { firstClosed(accepted.toList()) }
                assertIs<QuicConnectionEnd.OurFailure.Processing>(ended.end)
                val healthySide = accepted.single { it !== doomedSide }

                val passes = server.loop.counts.passes
                val second = Random(5).nextBytes(5_000)
                assertContentEquals(second, echoOver(healthyStream, second), "the other connection still echoes")
                assertTrue(server.loop.counts.passes > passes, "the loop kept passing")
                assertIs<ConnectionPhase.Established>(healthySide.state.value)
                healthy.connection.close(QuicError.NoError)
            }
        }

    /** The first of [connections] to close, and how it closed. */
    private suspend fun firstClosed(connections: List<CoreConnection>): Pair<CoreConnection, ConnectionPhase.Closed> =
        connections
            .map { connection -> connection.state.filterIsInstance<ConnectionPhase.Closed>().map { connection to it } }
            .merge()
            .first()

    /** The order the test keeps the server's offered connections in: as offered, or the reverse. */
    private enum class OfferOrder { AsOffered, Reversed }

    /** Sends random 1200-byte datagrams at [port] as fast as the socket takes them, until stopped. */
    private class Flood(
        private val port: Int,
        private val sent: AtomicLong,
    ) {
        @Volatile private var stopped = false

        fun stop() {
            stopped = true
        }

        fun run() {
            val random = Random(99)
            val datagram = ByteArray(1_200)
            DatagramChannel.open().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port))
                while (!stopped) {
                    random.nextBytes(datagram)
                    try {
                        socket.write(ByteBuffer.wrap(datagram))
                        sent.incrementAndGet()
                    } catch (refused: java.io.IOException) {
                        // The port closed under the flood: the server is gone, which is what is being tested.
                        return
                    }
                }
            }
        }
    }

    /** Throws from `quiche_conn_recv` for one connection once told to, so that connection's processing fails. */
    private class PlantingApi(
        private val real: QuicheApi,
    ) : QuicheApi by real {
        val accepted = ConcurrentLinkedQueue<QuicheConn>()

        @Volatile private var planted = 0L

        fun plant(conn: QuicheConn) {
            planted = conn.handle
        }

        override fun accept(
            scidAddr: Long,
            scidLen: Int,
            odcidAddr: Long,
            odcidLen: Int,
            localAddr: Long,
            localAddrLen: Int,
            peerAddr: Long,
            peerAddrLen: Int,
            config: com.ditchoom.quic.quiche.QuicheConfig,
        ): QuicheAccept =
            real
                .accept(scidAddr, scidLen, odcidAddr, odcidLen, localAddr, localAddrLen, peerAddr, peerAddrLen, config)
                .also { if (it is QuicheAccept.Made) accepted.add(it.conn) }

        override fun connRecv(
            conn: QuicheConn,
            buf: Long,
            bufLen: Int,
            recvInfo: QuicheRecvInfo,
        ): Int {
            if (conn.handle == planted) throw PlantedFailure()
            return real.connRecv(conn, buf, bufLen, recvInfo)
        }
    }

    private class PlantedFailure : IllegalStateException()
}

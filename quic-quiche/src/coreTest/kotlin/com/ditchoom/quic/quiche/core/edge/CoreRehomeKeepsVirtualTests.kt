package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.HalfCloseable
import com.ditchoom.network.NetworkId
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.trace.TraceEvent
import com.ditchoom.transport.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A report names the network a socket's address is on, and the connection is wanted on a socket of a port of its own
 * there (never the same port: no address is shared). The socket it has carries until the new one does. The platform may
 * refuse the new socket; the report was a hint, so the old socket stays the carrying one and is probed at once. Only the
 * old socket's own death or the idle timeout end the connection. Real core on virtual time.
 */
class CoreRehomeKeepsVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

    /** What the edge does for a report: names the network, then asks for a socket beside the carrying one. */
    private suspend fun VirtualPair.report(network: NetworkId = REHOME_NETWORK) {
        rehome(network)
        client.parts.reopen(ANY, RttPrior.CONFIGURED, network)
        runFor(1.milliseconds)
    }

    /** The new socket opens beside the old, on another port; the old carries until the path is validated, then it is left. */
    @Test
    fun aReportOpensASocketOnAFreshPortAndTheOldOneCarriesUntilTheNewOneDoes() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                val port = pair.clientPort()
                pair.report()
                assertEquals(1, pair.opensAsked, "no socket was asked for")
                pair.runUntil(within = 5.seconds) { pair.clientPort() != port }
                assertTrue(pair.clientPort() != port, "the connection never moved to the new socket")
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
                assertTrue("Migrated" in marks(pair), "the move did not land: ${marks(pair)}")
            }
        }

    /** The new socket is refused and the old one works: the connection lives, delivers, and its flight says why. */
    @Test
    fun aRefusedNewSocketKeepsTheOldSocketAndDataKeepsFlowing() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                val port = pair.clientPort()
                pair.refuseOpens = true
                pair.report()
                pair.runFor(2.seconds)
                assertEquals(1, pair.opensAsked, "the socket was not asked for")
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "a refused new socket ended the connection")
                assertEquals(port, pair.clientPort(), "the connection left its socket")
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
                assertTrue("ReopenKept" in marks(pair), "the flight does not say the new socket was refused: ${marks(pair)}")
            }
        }

    /**
     * The same refusal, and the old socket carries nothing (the path is dead): neither the refusal nor the probe nobody
     * answers ends the connection; the idle timeout does, since the report named a network that is there.
     */
    @Test
    fun aRefusedNewSocketOnADeadPathEndsAtTheIdleTimeout() =
        VirtualPair.with(options) { pair ->
            pair.defaultDark = true
            pair.refuseOpens = true
            val reportedAt = pair.now()
            pair.report()
            pair.runFor(10.seconds)
            assertEquals(1, pair.opensAsked, "the socket was not asked for")
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the refused socket, or its unanswered probe, ended the connection")
            pair.runUntil(within = 40.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            val ended = assertIs<EdgeEnd.Ended>(pair.client.connection.end())
            assertIs<ConnEnd.IdleTimeout>(ended.end)
            assertTrue(pair.now() - reportedAt <= IDLE_NANOS + GRACE_NANOS, "later than the idle limit: ${pair.now() - reportedAt}")
        }

    /** Two reports before the first move lands ask one socket: the open move serves the second. */
    @Test
    fun aSecondReportWhileTheMoveIsOpenAsksNothingMore() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                pair.report()
                pair.report()
                pair.runFor(2.seconds)
                assertEquals(1, pair.opensAsked, "the second report asked another socket")
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
            }
        }

    /** The path steps the client's flight recorded; the dump is loop work, so the pair is run until it is taken. */
    private suspend fun marks(pair: VirtualPair): List<String> =
        coroutineScope {
            val recorded = ArrayList<TraceEvent>()
            var dumped = false
            launch {
                pair.client.connection.dumpFlight(TraceSink { recorded += it })
                dumped = true
            }
            pair.runUntil { dumped }
            recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
        }

    private suspend fun CoroutineScope.cancellingChildren(body: suspend () -> Unit) {
        try {
            body()
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    private suspend fun echo(pair: VirtualPair): Int {
        val stream = pair.client.connection.openStream()
        stream.writeAvailableAndFree(payload(), 1.seconds)
        (stream as HalfCloseable).finishWriting()
        var got = 0
        while (true) {
            when (val read = stream.read(2.seconds).bufferOrNull()) {
                is ReadBuffer -> {
                    got += read.remaining()
                    read.freeIfNeeded()
                }
                else -> return got
            }
        }
    }

    private suspend fun CoroutineScope.echoOne(server: CoreConnection) {
        val stream = server.acceptStream()
        launch {
            while (true) {
                when (val read = stream.read(2.seconds).bufferOrNull()) {
                    is ReadBuffer -> stream.writeAvailableAndFree(read, 1.seconds)
                    else -> break
                }
            }
            (stream as HalfCloseable).finishWriting()
        }
    }

    private fun payload(): PlatformBuffer =
        BufferPool.io.allocate(ECHO.bytes).apply {
            repeat(ECHO) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
        const val ECHO = 600
        const val IDLE_NANOS = 30_000_000_000L

        /** What quiche's idle timeout may add to the limit: its own idle is the shorter of the two ends', never longer. */
        const val GRACE_NANOS = 2_000_000_000L
    }
}

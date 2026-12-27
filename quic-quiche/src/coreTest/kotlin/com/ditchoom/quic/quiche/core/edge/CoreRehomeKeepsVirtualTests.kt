package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.NetworkChange
import com.ditchoom.quic.quiche.core.conn.NetworkWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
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
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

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

    /**
     * The network was reported gone and the old socket carries nothing (a dead path), then the same address is reported on
     * another network. No validation is waited for (RFC 9000 §9.2): the pass that follows the new socket's opening sends
     * what the outage lost out of it, carrying the stream's data (the echo is back one round trip after the report, which a datagram of only a
     * PATH_CHALLENGE, the data following on its answer, would make two), and the server hears from the new port one one-way later.
     */
    @Test
    fun aDeadOldPathMovesAtOnceAndTheFirstDatagramOnTheNewSocketCarriesTheLostData() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                val oldPort = pair.clientPort()
                pair.deadClientPorts += oldPort
                pair.client.parts.conn
                    .submit(NetworkWork(NetworkChange.Gone))
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runFor(1.seconds)
                assertEquals(0, echoed, "the dead old socket delivered")
                val reportedAt = pair.now()
                pair.report()
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
                val first = pair.receivedAtServer.first { it.address.port != oldPort && it.at >= reportedAt }
                val oneWay = pair.oneWay.inWholeNanoseconds
                assertTrue(
                    first.at - reportedAt <= oneWay + REPORT_RUN_NANOS,
                    "the new socket's first datagram waited: ${first.at - reportedAt}",
                )
                assertTrue(
                    pair.now() - reportedAt <= 2 * oneWay + REPORT_RUN_NANOS + 2 * oneWay / 10,
                    "the echo took more than one round trip after the report: ${pair.now() - reportedAt}",
                )
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
                assertTrue("Migrated" in marks(pair), "the move did not land: ${marks(pair)}")
            }
        }

    /**
     * The move was made at once and the new path then fails validation (the network under the new socket carries nothing
     * yet): the connection goes back to the old socket, which stays, and the failure is recorded; nothing ends the connection.
     */
    @Test
    fun aMoveMadeAtOnceWhosePathFailsValidationGoesBackToTheOldSocketAndEndsNothing() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                val oldPort = pair.clientPort()
                val newPort = oldPort + 1
                pair.movePorts.addLast(newPort)
                pair.deadClientPorts += oldPort
                pair.deadClientPorts += newPort
                pair.client.parts.conn
                    .submit(NetworkWork(NetworkChange.Gone))
                launch { echo(pair) }
                pair.runFor(1.seconds)
                pair.report()
                pair.runFor(5.seconds)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "a failed validation ended the connection")
                assertTrue("ProbeFailed" in marks(pair), "the failed validation was not recorded: ${marks(pair)}")
                assertEquals(oldPort, pair.clientPort(), "the connection left its old socket for a path that never validated")
            }
        }

    /** The old path carries: the new path is probed beside it, the data never waits, and the old socket is kept until the new one is validated. */
    @Test
    fun anAnsweringOldPathKeepsCarryingWhileTheNewPathIsProbed() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                val oldPort = pair.clientPort()
                var echoed = 0
                launch { echoed = echo(pair) }
                val reportedAt = pair.now()
                pair.report()
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
                val oneWay = pair.oneWay.inWholeNanoseconds
                assertTrue(
                    pair.now() - reportedAt <= 2 * oneWay + REPORT_RUN_NANOS + 2 * oneWay / 10,
                    "the echo waited for the new path: ${pair.now() - reportedAt}",
                )
                assertTrue(
                    pair.receivedAtServer.any { it.address.port == oldPort && it.at >= reportedAt },
                    "the old socket carried nothing",
                )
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
        (stream as OwnedHalfCloseable).finishWriting()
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
            (stream as OwnedHalfCloseable).finishWriting()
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
        const val REPORT_RUN_NANOS = 1_000_000L
        const val IDLE_NANOS = 30_000_000_000L

        /** What quiche's idle timeout may add to the limit: its own idle is the shorter of the two ends', never longer. */
        const val GRACE_NANOS = 2_000_000_000L
    }
}

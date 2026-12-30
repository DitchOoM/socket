package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.core.conn.networkWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What the system says about a network (changed, lost, gone) is a hint. It makes the connection probe at once; it never
 * ends it. The socket's own final error, the connection's close, the peer and the idle timeout do. Real core on virtual
 * time: a report, then the path alive (data keeps flowing) or dead (the idle timeout ends it, as the reason the report
 * gave), and a pinned connection that never leaves its network.
 */
class CoreNetworkHintsVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    /** A network without the socket's address is reported, and the socket still carries: the connection lives and delivers. */
    @Test
    fun aReportOfAnotherAddressEndsNothingAndDataKeepsFlowing() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.Moved))
                pair.runFor(2.seconds)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the report ended the connection")
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
            }
        }

    /** The same for a network reported gone and one reported back, whichever order they come in. */
    @Test
    fun aReportOfNoNetworkThenAnotherAddressThenNoneAtAllStillDeliversWhatTheSocketCarries() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.Gone))
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.Moved))
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.Gone))
                pair.runFor(1.seconds)
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
            }
        }

    /**
     * The report arrives and the path really is dead: the connection is not ended by the report, and not ended by a probe
     * that nothing answers either; the idle timeout ends it, as the reason the report gave. A probe could end it sooner only
     * by the socket's own final error, which a dark link does not give (the carrying socket's final error is
     * ConnTests' `aSocketThatFailsForGoodWhenProbedAfterANetworkReportEndsAtThatMoment`).
     */
    @Test
    fun aReportOfAnotherAddressOnADeadPathEndsAtTheIdleTimeoutAsLocalAddressGone() =
        VirtualPair.with(options) { pair ->
            pair.defaultDark = true
            val reportedAt = pair.now()
            pair.client.parts.conn
                .submit(networkWork(NetworkChange.Moved))
            pair.runFor(10.seconds)
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the report, or its unanswered probe, ended the connection")
            pair.runUntil(within = 40.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            val ended = assertIs<EdgeEnd.Ended>(pair.client.connection.end())
            assertSame(ConnEnd.LocalAddressGone, ended.end)
            assertTrue(pair.now() - reportedAt <= IDLE_NANOS + GRACE_NANOS, "later than the idle limit: ${pair.now() - reportedAt}")
        }

    @Test
    fun aReportOfNoNetworkOnADeadPathEndsAtTheIdleTimeoutAsNetworkLost() =
        VirtualPair.with(options) { pair ->
            pair.defaultDark = true
            val reportedAt = pair.now()
            pair.client.parts.conn
                .submit(networkWork(NetworkChange.Gone))
            pair.runFor(10.seconds)
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
            pair.runUntil(within = 40.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            assertSame(ConnEnd.NetworkLost, assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertTrue(pair.now() - reportedAt <= IDLE_NANOS + GRACE_NANOS)
        }

    /**
     * A sign of life shows the report was stale: the reason of a later idle timeout is the plain one. The path carries
     * until the peer is silenced, long after the report.
     */
    @Test
    fun aSignOfLifeAfterTheReportMakesALaterIdleTimeoutAnIdleTimeout() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.Moved))
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                pair.defaultDark = true
                pair.runUntil(within = 60.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
                assertIs<ConnEnd.IdleTimeout>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            }
        }

    /**
     * A pinned connection whose radio is reported lost, while its socket still carries: the connection lives and delivers
     * on that socket, and no second socket is ever asked for, so nothing leaves on another network.
     */
    @Test
    fun aPinnedRadioReportedLostEndsNothingAndNeverUsesAnotherNetwork() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.PinnedLost))
                pair.runFor(2.seconds)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the report ended the connection")
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
                assertEquals(1, pair.mostClientSockets, "a second socket was held")
                assertEquals(0, pair.opensAsked, "a socket on another network was asked for")
                assertEquals(0, pair.strayDatagrams)
            }
        }

    /** The pinned network is lost for good: the connection waits, probing its one socket, and the idle timeout ends it as NetworkLost. */
    @Test
    fun aPinnedRadioLostOnADeadPathEndsAtTheIdleTimeoutAsNetworkLostOnItsOwnSocketOnly() =
        VirtualPair.with(options) { pair ->
            pair.defaultDark = true
            val reportedAt = pair.now()
            pair.client.parts.conn
                .submit(networkWork(NetworkChange.PinnedLost))
            pair.runFor(10.seconds)
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the report ended the connection")
            pair.runUntil(within = 40.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            assertSame(ConnEnd.NetworkLost, assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertTrue(pair.now() - reportedAt <= IDLE_NANOS + GRACE_NANOS)
            assertEquals(1, pair.mostClientSockets)
            assertEquals(0, pair.opensAsked)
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
        const val ECHO = 600
        const val IDLE_NANOS = 30_000_000_000L

        /** What quiche's idle timeout may add to the limit: its own idle is the shorter of the two ends', never longer. */
        const val GRACE_NANOS = 2_000_000_000L
    }
}

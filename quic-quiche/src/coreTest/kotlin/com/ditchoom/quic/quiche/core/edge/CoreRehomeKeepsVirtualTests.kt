package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.HalfCloseable
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.life.ConnEnd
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
import kotlin.time.Duration.Companion.seconds

/**
 * A report names the network a socket's address is on, and the socket is reopened on it. The platform may refuse the
 * reopen; the report was a hint, so the old socket stays the carrying one and is probed at once. Only the socket's own
 * final failure or the idle timeout end the connection. Real core on virtual time.
 */
class CoreRehomeKeepsVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

    /** The reopen is refused and the old socket really works: the connection lives, delivers, and its flight says why. */
    @Test
    fun aRefusedReopenKeepsTheOldSocketAndDataKeepsFlowing() =
        VirtualPair.with(options) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { echoOne(serverSide) }
                val port = pair.clientPort()
                pair.rehome(MOVE_NETWORK)
                pair.runFor(1.seconds)
                pair.refuseCarryingReopen = true
                pair.rehome()
                pair.runFor(2.seconds)
                assertEquals(1, pair.carryingReopens, "the reopen was not asked")
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "a refused reopen ended the connection")
                assertEquals(port, pair.clientPort(), "the connection left its socket")
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
                assertIs<EdgeEnd.Open>(pair.client.connection.end())
                assertTrue("ReopenKept" in marks(pair), "the flight does not say the reopen was refused: ${marks(pair)}")
            }
        }

    /**
     * The same refusal, and the old socket carries nothing (the path is dead): the refusal does not end the connection and
     * neither does the probe nobody answers; the idle timeout does, as the plain idle timeout, since the report named a
     * network that is there.
     */
    @Test
    fun aRefusedReopenOnADeadPathEndsAtTheIdleTimeout() =
        VirtualPair.with(options) { pair ->
            pair.rehome(MOVE_NETWORK)
            pair.runFor(1.seconds)
            pair.defaultDark = true
            pair.refuseCarryingReopen = true
            val reportedAt = pair.now()
            pair.rehome()
            pair.runFor(10.seconds)
            assertEquals(1, pair.carryingReopens, "the reopen was not asked")
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the refused reopen, or its unanswered probe, ended the connection")
            pair.runUntil(within = 40.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            val ended = assertIs<EdgeEnd.Ended>(pair.client.connection.end())
            assertIs<ConnEnd.IdleTimeout>(ended.end)
            assertTrue(pair.now() - reportedAt <= IDLE_NANOS + GRACE_NANOS, "later than the idle limit: ${pair.now() - reportedAt}")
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
        const val ECHO = 600
        const val IDLE_NANOS = 30_000_000_000L

        /** What quiche's idle timeout may add to the limit: its own idle is the shorter of the two ends', never longer. */
        const val GRACE_NANOS = 2_000_000_000L
    }
}

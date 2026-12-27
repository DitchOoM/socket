package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.encodeToNative
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.quiche.replay.conditions.LOCALHOST
import com.ditchoom.quic.read
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A client's socket that moves back to an address it left, as an OS may hand a new socket a port a closed one had,
 * is followed there like any other move: the client probes it afresh and migrates, and the server follows its peer
 * back to an address it saw before. On real core ends over virtual time.
 */
class CoreMoveBackVirtualTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aSocketThatMovesBackToAPortItLeftMigratesThereAndCarriesStreams() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            launch { runCatching { while (true) echoOne(serverSide) } }
            var migrated = 0
            val counting = launch { while (true) migrated = migrations(pair) }
            val first = pair.clientPort()
            move(pair)
            pair.runUntil { migrated == 1 }
            pair.movePorts.addLast(first)
            val from = pair.now()
            move(pair)
            pair.runUntil(within = 5.seconds) { migrated == 2 }
            counting.cancel()
            assertEquals(first, pair.clientPort())
            assertTrue(pair.sentBy(End.Client, from).isNotEmpty(), "the client sent from the address it moved back to")
            var echoed = 0
            launch { echoed = echo(pair) }
            pair.runUntil(within = 5.seconds) { echoed > 0 }
            assertEquals(PAYLOAD, echoed, "the stream opened after the move back was echoed whole")
            var dumped = false
            var serverDrops = emptyList<TraceEvent.Drop>()
            launch {
                serverDrops = flight(serverSide).filterIsInstance<TraceEvent.Drop>()
                dumped = true
            }
            pair.runUntil { dumped }
            assertEquals(emptyList(), serverDrops, "the server had a socket for every datagram it wrote to its peer")
        }

    /**
     * A peer that challenges the path the client just left, as ngtcp2 does after every move (interop run 47872271451:
     * move 5 of 5 landed on a port move 2 had used, and was never validated): quiche answers the late challenge on the
     * left path and gives it a spare id, so the path is no longer one nothing uses. The client's later probe of that
     * 4-tuple must still be a new path's, validated afresh, not the stale validated path's: it reports no new
     * `Validated`, and goes out unpadded.
     */
    @Test
    fun aSocketThatMovesBackToAPortWhosePathThePeerChallengedAfterTheLeaveMigratesThere() {
        val late = ChallengesLeftPath()
        VirtualPair.with(options, serverApi = late::over) { pair ->
            val serverSide = pair.accept()
            launch { runCatching { while (true) echoOne(serverSide) } }
            var migrated = 0
            val counting = launch { while (true) migrated = migrations(pair) }
            val serverAt = InetSocketAddress(LOCALHOST, pair.server.port).toPathKey()
            move(pair)
            pair.runUntil { migrated == 1 }
            val first = pair.clientPort()
            move(pair)
            pair.runUntil { migrated == 2 }
            late.challenge(serverAt, InetSocketAddress(LOCALHOST, first).toPathKey())
            var echoed = 0
            launch { echoed = echo(pair) }
            pair.runUntil(within = 5.seconds) { echoed > 0 }
            pair.runFor(2.seconds)
            move(pair)
            pair.runUntil(within = 5.seconds) { migrated == 3 }
            pair.movePorts.addLast(first)
            move(pair)
            pair.runUntil(within = 10.seconds) { migrated == 4 }
            counting.cancel()
            assertEquals(first, pair.clientPort(), "the client moved back to the port the peer had challenged")
        }
    }

    /** The same peer, move after move: the id a left path was given to answer its challenge comes back, so no move costs one. */
    @Test
    fun aPeerThatChallengesEachPathTheClientLeftCostsItNoId() {
        val late = ChallengesLeftPath()
        VirtualPair.with(options, serverApi = late::over) { pair ->
            val serverSide = pair.accept()
            launch { runCatching { while (true) echoOne(serverSide) } }
            val serverAt = InetSocketAddress(LOCALHOST, pair.server.port).toPathKey()
            pair.runFor(1.seconds)
            val spare = pair.clientSpareIds()
            for (n in 1..MOVES_CHALLENGED) {
                val left = pair.clientPort()
                move(pair)
                pair.runUntil(within = 5.seconds) { pair.clientPort() != left }
                late.challenge(serverAt, InetSocketAddress(LOCALHOST, left).toPathKey())
                repeat(2) {
                    var echoed = 0
                    launch { echoed = echo(pair) }
                    pair.runUntil(within = 5.seconds) { echoed > 0 }
                    pair.runFor(1.seconds)
                }
                assertEquals(spare, pair.clientSpareIds(), "spare ids after move $n")
            }
        }
    }

    /** The server's quiche, which can be told to challenge a path of its own. */
    private class ChallengesLeftPath {
        private var api: QuicheApi? = null
        private var conn: QuicheConn? = null

        fun over(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connRecv(
                    conn: QuicheConn,
                    buf: Long,
                    bufLen: Int,
                    info: QuicheRecvInfo,
                ): Int {
                    this@ChallengesLeftPath.conn = conn
                    return inner.connRecv(conn, buf, bufLen, info)
                }
            }.also { api = inner }

        /** The server asks for a PATH_CHALLENGE toward [peer] from [local]. */
        fun challenge(
            local: PathKey,
            peer: PathKey,
        ) {
            val from = local.encodeToNative(BufferFactory.Default)
            val to = peer.encodeToNative(BufferFactory.Default)
            try {
                api!!.connProbePath(conn!!, from.address, from.length, to.address, to.length)
            } finally {
                from.free()
                to.free()
            }
        }
    }

    private fun move(pair: VirtualPair) = pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())

    private suspend fun flight(pair: VirtualPair): List<TraceEvent> = flight(pair.client.connection)

    private suspend fun flight(connection: CoreConnection): List<TraceEvent> {
        val recorded = ArrayList<TraceEvent>()
        connection.dumpFlight(TraceSink { recorded += it })
        return recorded
    }

    private suspend fun migrations(pair: VirtualPair): Int =
        flight(pair).filterIsInstance<TraceEvent.PathState>().count { it.phase == "Migrated" }

    /** Writes [PAYLOAD] bytes on a new stream and answers how many came back before the server's FIN. */
    private suspend fun echo(pair: VirtualPair): Int {
        val stream = pair.client.connection.openStream()
        stream.writeAvailable(payload(), 1.seconds)
        (stream as OwnedHalfCloseable).finishWriting()
        var got = 0
        while (true) {
            when (val read = stream.read(1.seconds).bufferOrNull()) {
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
                when (val read = stream.read(1.seconds).bufferOrNull()) {
                    is ReadBuffer -> stream.writeAvailableAndFree(read, 1.seconds)
                    else -> break
                }
            }
            (stream as OwnedHalfCloseable).finishWriting()
        }
    }

    private fun payload(): PlatformBuffer =
        BufferFactory.Default.allocate(PAYLOAD.bytes).apply {
            repeat(PAYLOAD) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val PAYLOAD = 600

        /** More moves than ids to spare. */
        const val MOVES_CHALLENGED = 9

        /** What the pair's socket is asked to bind to; it picks the port itself. */
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
    }
}

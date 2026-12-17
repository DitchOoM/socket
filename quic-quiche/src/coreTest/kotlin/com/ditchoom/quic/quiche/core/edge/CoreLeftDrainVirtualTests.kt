package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.HalfCloseable
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.transport.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Once a move lands, the socket it left is read, never written, for a bounded drain: what the server had in flight
 * to it still reaches the connection. Real core ends over virtual time, on a link that delivers a datagram only to the
 * port it was addressed to, as real sockets do.
 */
class CoreLeftDrainVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

    /**
     * A download in flight when the move lands: what the server sent toward the left socket is read there, so the server
     * loses none of it and resends nothing, and the stream arrives byte-exact.
     */
    @Test
    fun whatTheServerHadInFlightToTheLeftSocketIsReadDuringTheDrain() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            val serverSide = pair.accept()
            launch { download(pair, serverSide) }
            val reading = Reading()
            launch { reading.all(pair) }
            pair.runUntil { reading.got >= DOWNLOAD / 8 }
            move(pair)
            pair.runUntil(within = 10.seconds) { reading.done }
            assertEquals(DOWNLOAD, reading.got, "every byte of the download arrived")
            assertTrue(reading.exact, "the download arrived in order")
            assertTrue(pair.promotedAt > 0, "the move landed")
            val lost = serverLost(pair, serverSide)
            assertEquals(0L, lost, "the server declared packets lost: they died with the left socket")
            assertTrue(pair.leftReads > 0, "nothing the server sent toward the left socket was read there")
            assertTrue(
                pair.clientIdlePathsRecv() > pair.idleRecvAtPromotion,
                "quiche counted none of the left socket's datagrams on the path it left: ${pair.idleRecvAtPromotion} at the landing",
            )
            assertEquals(0, pair.leftTagged, "the connection addressed datagrams to the left socket")
        }

    /**
     * The order that is suspected of stalling a download for good, forced with no clock: every datagram the server sends toward
     * the left socket is lost, as if it arrived after the socket was closed. This library's server resends what it had in
     * flight on the path it moved off, so the download still arrives byte-exact.
     */
    @Test
    fun whatTheServerSentTheLeftSocketAfterItIsClosedIsResentOnTheNewPath() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            val serverSide = pair.accept()
            launch { download(pair, serverSide) }
            val reading = Reading()
            launch { reading.all(pair) }
            pair.runUntil { reading.got >= DOWNLOAD / 8 }
            pair.leftDeaf = true
            move(pair)
            pair.runUntil(within = 10.seconds) { reading.done }
            assertTrue(pair.lostToDeafLeft > 0, "the order was not forced: the server sent nothing toward the left socket")
            assertEquals(DOWNLOAD, reading.got, "every byte of the download arrived")
            assertTrue(reading.exact, "the download arrived in order")
        }

    /** The drain ends at its bound, about three PTOs of the path the move left, and the left socket is closed then. */
    @Test
    fun theDrainEndsAtItsBoundAndTheLeftSocketIsClosed() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            val first = pair.clientPort()
            move(pair)
            pair.runUntil { pair.promotedAt > 0 }
            val landed = pair.promotedAt
            pair.runFor(SHORT_OF_THE_BOUND)
            assertEquals(first, pair.leftPort(), "the left socket was closed before its bound")
            assertEquals(2, pair.clientSockets)
            pair.runUntil(within = 5.seconds) { pair.leftPort() == null }
            val drained = (pair.now() - landed).nanoseconds
            assertEquals(1, pair.leftsClosed, "the left socket was closed once")
            assertEquals(1, pair.clientSockets)
            assertTrue(drained in SHORT_OF_THE_BOUND..PAST_THE_BOUND, "the drain lasted $drained")
        }

    /** The connection reaching its close point ends the drain at once: nothing the left socket holds matters now. */
    @Test
    fun theDrainEndsAtOnceAtTheClosePoint() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            move(pair)
            pair.runUntil { pair.promotedAt > 0 }
            pair.runFor(ONE_PASS)
            assertTrue(pair.leftPort() != null, "the left socket was not drained")
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runFor(ONE_PASS)
            assertEquals(1, pair.leftsClosed, "the left socket outlived the close point")
            assertTrue(pair.now() - pair.promotedAt < SHORT_OF_THE_BOUND.inWholeNanoseconds)
        }

    /** A move during the drain ends it first: the sockets stay two, and the move lands without waiting for the bound. */
    @Test
    fun aMoveDuringTheDrainEndsItFirst() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            val serverSide = pair.accept()
            launch { runCatching { while (true) echoOne(serverSide) } }
            move(pair)
            pair.runUntil { pair.promotedAt > 0 }
            val firstLanding = pair.promotedAt
            val firstMove = pair.clientPort()
            move(pair)
            pair.runUntil(within = 5.seconds) { pair.promotedAt != firstLanding }
            assertEquals(1, pair.leftsClosed, "the first move's left socket was closed for the second move")
            assertEquals(2, pair.mostClientSockets, "a third socket was held")
            assertTrue(pair.clientPort() != firstMove, "the second move landed")
            assertTrue(pair.promotedAt - firstLanding < SHORT_OF_THE_BOUND.inWholeNanoseconds * 4)
            var echoed = 0
            launch { echoed = echo(pair) }
            pair.runUntil(within = 2.seconds) { echoed > 0 }
            assertEquals(ECHO, echoed)
        }

    private fun move(pair: VirtualPair) = pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())

    private suspend fun CoroutineScope.serverLost(
        pair: VirtualPair,
        server: CoreConnection,
    ): Long {
        var read: QuicStatsRead? = null
        launch { read = server.stats() }
        pair.runUntil { read != null }
        return assertIs<QuicStatsRead.Read>(read).stats.packetsLost
    }

    /** What the client read of the download: how many bytes, and whether each was the one expected there. */
    private class Reading {
        var got = 0
        var exact = true
        var done = false

        suspend fun all(pair: VirtualPair) {
            val stream = pair.client.connection.openStream()
            stream.writeAvailable(
                BufferPool.io
                    .allocate(1.bytes)
                    .apply { writeByte(1) }
                    .also { it.resetForRead() },
                1.seconds,
            )
            (stream as HalfCloseable).finishWriting()
            while (true) {
                when (val read = stream.read(5.seconds).bufferOrNull()) {
                    is ReadBuffer -> {
                        val buffer = read
                        while (buffer.remaining() > 0) {
                            if (buffer.readByte() != (got % PATTERN).toByte()) exact = false
                            got++
                        }
                        buffer.freeIfNeeded()
                    }
                    else -> break
                }
            }
            done = true
        }
    }

    /**
     * The server answers a stream's request with [DOWNLOAD] bytes, a [CHUNK] every [PACE] of virtual time so some is
     * always in flight, then its FIN.
     */
    private suspend fun download(
        pair: VirtualPair,
        server: CoreConnection,
    ) {
        val stream = server.acceptStream()
        stream.read(5.seconds)
        var sent = 0
        while (sent < DOWNLOAD) {
            val chunk = minOf(CHUNK, DOWNLOAD - sent)
            val buffer = BufferPool.io.allocate(chunk.bytes)
            for (i in 0 until chunk) buffer.writeByte(((sent + i) % PATTERN).toByte())
            buffer.resetForRead()
            try {
                while (buffer.remaining() > 0) stream.writeAvailable(buffer, 5.seconds)
            } finally {
                buffer.freeNativeMemory()
            }
            sent += chunk
            pair.feedTimer.until(Nanos(pair.clock.at.value + PACE.inWholeNanoseconds))
        }
        (stream as HalfCloseable).finishWriting()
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
        const val DOWNLOAD = 256 * 1024
        const val CHUNK = 8 * 1024
        val PACE = 10.milliseconds
        const val PATTERN = 251
        const val ECHO = 600

        /** Short of three PTOs of a 60 ms round trip, each at least the round trip and quiche's 25 ms ack delay. */
        val SHORT_OF_THE_BOUND = 150.milliseconds

        /** Past three PTOs of that path once its variance settles. */
        val PAST_THE_BOUND = 1.seconds
        val ONE_PASS = 1.milliseconds
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
    }
}

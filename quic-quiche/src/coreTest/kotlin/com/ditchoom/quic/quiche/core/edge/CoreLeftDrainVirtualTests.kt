package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.core.conn.networkWork
import com.ditchoom.quic.quiche.core.loop.MAX_PER_PASS
import com.ditchoom.quic.quiche.core.loop.MoveEvent
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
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
 * Once a move lands, the socket it left is read, never written, until an event ends it: what the server had in flight
 * to it still reaches the connection, however late. No clock closes it: a stock quiche server never resends what it
 * sent toward an address it left, so a socket closed early loses that data for good. Real core ends over virtual time,
 * on a link that delivers a datagram only to the port it was addressed to, as real sockets do.
 *
 * The ends: its own final failure, the connection's close point, and a further move that needs the slot (it is read
 * empty first). What the system says about a network never ends it.
 */
class CoreLeftDrainVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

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

    /**
     * The server's datagrams toward the left socket arrive well past three PTOs of the path the move left (what the client
     * used to wait): the socket is still open and reads them and hands them to the connection (this library's server
     * had resent them on the new path already, so quiche takes them as duplicates; the Netty test has the stock server).
     */
    @Test
    fun theLeftSocketIsStillReadFarPastThreePtosAndWhatArrivesThereLateIsDelivered() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { download(pair, serverSide) }
                val reading = Reading()
                launch { reading.all(pair) }
                pair.runUntil { reading.got >= DOWNLOAD / 8 }
                pair.holdLeft = true
                val first = pair.clientPort()
                move(pair)
                pair.runUntil { pair.promotedAt > 0 && pair.heldForLeft() > 0 }
                pair.runFor(FAR_PAST_THE_OLD_BOUND)
                assertEquals(first, pair.leftPort(), "the left socket was closed before anything arrived on it")
                assertEquals(0, pair.leftsClosed)
                val readBefore = pair.leftReads
                val held = pair.heldForLeft()
                pair.releaseLeft()
                pair.runFor(ONE_PASS)
                assertEquals(
                    held,
                    pair.leftReads - readBefore,
                    "what the server sent the left socket arrived after the old bound and was read",
                )
                assertEquals(first, pair.leftPort())
                pair.runUntil(within = 10.seconds) { reading.done }
                assertEquals(DOWNLOAD, reading.got)
                assertTrue(reading.exact)
            }
        }

    /**
     * A network reported gone is a hint, and ends nothing: the left socket stays open and what arrives on it afterwards is
     * still delivered.
     */
    @Test
    fun aNetworkReportedGoneDoesNotCloseTheLeftSocketAndWhatArrivesAfterwardsIsDelivered() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { download(pair, serverSide) }
                val reading = Reading()
                launch { reading.all(pair) }
                pair.runUntil { reading.got >= DOWNLOAD / 8 }
                pair.holdLeft = true
                move(pair)
                pair.runUntil { pair.promotedAt > 0 && pair.heldForLeft() > 0 }
                pair.client.parts.conn
                    .submit(networkWork(NetworkChange.Gone))
                pair.runFor(FAR_PAST_THE_OLD_BOUND)
                assertTrue(pair.leftPort() != null, "the network report closed the left socket")
                val readBefore = pair.leftReads
                pair.releaseLeft()
                pair.runFor(ONE_PASS)
                assertTrue(pair.leftReads > readBefore, "nothing arriving after the report was read on the left socket")
                assertEquals(0, pair.leftsClosed)
                pair.runUntil(within = 10.seconds) { reading.done }
                assertEquals(DOWNLOAD, reading.got)
            }
        }

    /**
     * An unreachable port reported on a read of the left socket is a report about a datagram, not the end of the socket:
     * it stays open and reads on.
     */
    @Test
    fun anUnreachablePortReportedOnTheLeftSocketDoesNotCloseIt() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            move(pair)
            pair.runUntil { pair.promotedAt > 0 }
            pair.leftFault = DatagramRefusal.PeerRefusal.Unreachable.Port
            pair.runFor(FAR_PAST_THE_OLD_BOUND)
            assertTrue(pair.leftPort() != null, "a port unreachable closed the left socket")
            assertEquals(0, pair.leftsClosed)
        }

    /** A read that finds the left socket closed ends it, and the flight says why. */
    @Test
    fun aLeftSocketFoundClosedOnAReadIsClosedAndTheFlightSaysSo() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            move(pair)
            pair.runUntil { pair.promotedAt > 0 }
            pair.leftFault = DatagramRefusal.LinkRefusal.Closed
            pair.runUntil(within = 5.seconds) { pair.leftsClosed == 1 }
            pair.runFor(ONE_PASS)
            assertTrue("LeftClosedSocketFailed" in marks(pair), "the flight does not say why: ${marks(pair)}")
        }

    /**
     * A close of the left socket asked while datagrams sit unread in its receive buffer (a further move asks it the same
     * way) reads it empty first: they reach the connection, where a close first would have lost them.
     */
    @Test
    fun aLeftSocketTheConnectionClosesIsReadEmptyBeforeItGoes() = theLastLookReadsWhatIsHeld {}

    /** An answer to an earlier datagram waits before them: the read that brings it brings nothing else, and the last look goes on. */
    @Test
    fun aLeftSocketIsReadEmptyPastAPortUnreachable() =
        theLastLookReadsWhatIsHeld { it.leftFault = DatagramRefusal.PeerRefusal.Unreachable.Port }

    private fun theLastLookReadsWhatIsHeld(before: (VirtualPair) -> Unit) =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { download(pair, serverSide) }
                val reading = Reading()
                launch { reading.all(pair) }
                pair.runUntil { reading.got >= DOWNLOAD / 8 }
                pair.holdLeft = true
                move(pair)
                pair.runUntil { pair.promotedAt > 0 && pair.heldForLeft() > 0 }
                // More than one pass reads (MAX_PER_PASS): the last look goes on past it.
                pair.keepJunkForLeft(2 * MAX_PER_PASS)
                val held = pair.heldForLeft()
                val readBefore = pair.leftReads
                pair.releaseLeft()
                before(pair)
                // The ask arrives while the datagrams sit unread in the socket: the loop's reads came before its work.
                val loop = pair.client.loop
                pair.client.parts.loopEndpoint
                    .ask(MoveEvent.CloseBeside(SocketTicket.FIRST), loop.poller, loop)
                assertEquals(held, pair.leftReads - readBefore, "the datagrams in the left socket's buffer were not read before it closed")
                assertEquals(1, pair.leftsClosed)
                pair.runFor(ONE_PASS)
                assertTrue("LeftClosedMoveGivenUp" in marks(pair), "the flight does not say why: ${marks(pair)}")
                pair.runUntil(within = 10.seconds) { reading.done }
                assertEquals(DOWNLOAD, reading.got)
            }
        }

    /** The connection reaching its close point ends it at once: nothing the left socket holds matters now. */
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
        }

    /** A further move closes the left socket first: the sockets stay two, and the move lands. */
    @Test
    fun aFurtherMoveClosesTheLeftSocketFirstAndTheFlightSaysSo() =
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
            assertTrue("LeftClosedFurtherMove" in marks(pair), "the flight does not say why: ${marks(pair)}")
            var echoed = 0
            launch { echoed = echo(pair) }
            pair.runUntil(within = 2.seconds) { echoed > 0 }
            assertEquals(ECHO, echoed)
        }

    /**
     * A left socket that always has more to give, and a further move asked: the last look reads at most
     * [LAST_LOOK_LIMIT] datagrams (4 MiB of 1 KiB ones, written out here so the test does not follow the constant), the left socket closes, and the move and the loop's other work go
     * on. Without the bound the look reads until the flood's cap.
     */
    @Test
    fun aLeftSocketThatAlwaysHasMoreDoesNotHoldTheLoopWhenAFurtherMoveAsksForIt() =
        VirtualPair.with(options, delivery = Delivery.ToAddress) { pair ->
            cancellingChildren {
                val serverSide = pair.accept()
                launch { runCatching { while (true) echoOne(serverSide) } }
                move(pair)
                pair.runUntil { pair.promotedAt > 0 }
                pair.runFor(ONE_PASS)
                assertTrue(pair.leftPort() != null, "the left socket was not kept")
                pair.floodLeft = true
                val before = pair.leftFlooded
                val loop = pair.client.loop
                pair.client.parts.loopEndpoint.ask(
                    MoveEvent.OpenBeside(SocketTicket.FIRST.next().next(), ANY, RttPrior.CONFIGURED, pair.freshNetwork()),
                    loop.poller,
                    loop,
                )
                val read = pair.leftFlooded - before
                assertTrue(read > 0, "the flood was not read at all")
                assertTrue(read <= LAST_LOOK_LIMIT, "the last look read $read datagrams of a flood")
                assertEquals(1, pair.leftsClosed, "the left socket was not closed for the move")
                var echoed = 0
                launch { echoed = echo(pair) }
                pair.runUntil(within = 5.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed)
            }
        }

    /** What the body launched is cancelled when it ends, as it fails or passes, so the run ends with the body and not with them. */
    private suspend fun CoroutineScope.cancellingChildren(body: suspend () -> Unit) {
        try {
            body()
        } finally {
            coroutineContext.cancelChildren()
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
                BufferFactory
                    .deterministic()
                    .allocate(1.bytes)
                    .apply { writeByte(1) }
                    .also { it.resetForRead() },
                1.seconds,
            )
            (stream as OwnedHalfCloseable).finishWriting()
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
        stream.read(5.seconds).bufferOrNull()?.freeIfNeeded()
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
        (stream as OwnedHalfCloseable).finishWriting()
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
        const val DOWNLOAD = 256 * 1024

        /** Datagrams the last look at a left socket may read, however many it gives: 32 reads of 128. */
        const val LAST_LOOK_LIMIT = 4096
        const val CHUNK = 8 * 1024
        val PACE = 10.milliseconds
        const val PATTERN = 251
        const val ECHO = 600

        /** Far past three PTOs of the 60 ms round trip the left socket used to be read for. */
        val FAR_PAST_THE_OLD_BOUND = 5.seconds
        val ONE_PASS = 1.milliseconds
        val ANY = PeerKey.v4(0, 0L)
    }
}

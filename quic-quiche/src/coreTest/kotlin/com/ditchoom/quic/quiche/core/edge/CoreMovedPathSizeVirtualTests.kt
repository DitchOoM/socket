@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.writeFully
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.read
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A real core client moves from a link that carries every size to one of a mobile interface's 1440 bytes, 80 ms there and
 * back, and then uploads or downloads: the bytes arrive in seconds. The moved path used to send 1452-byte datagrams from
 * the start, which such a link loses every one of, and the transfer stood still until the client moved back.
 */
class CoreMovedPathSizeVirtualTests {
    @Test
    fun anUploadOverIpv4FinishesAfterAMoveToAMobileLink() = transfers(OVER_IPV4, End.Client)

    @Test
    fun anUploadOverIpv6FinishesAfterAMoveToAMobileLink() = transfers(OVER_IPV6, End.Client)

    @Test
    fun aDownloadOverIpv4FinishesAfterAMoveToAMobileLink() = transfers(OVER_IPV4, End.Server)

    @Test
    fun aDownloadOverIpv6FinishesAfterAMoveToAMobileLink() = transfers(OVER_IPV6, End.Server)

    private fun transfers(
        carries: Int,
        sender: End,
    ) = VirtualPair.with(coreTestOptions.sizedBy(DatagramSize.Probed), oneWay = 40.milliseconds) { pair ->
        val accepted = pair.accept()
        moves(pair, carries)
        val (from, to) = if (sender == End.Client) pair.client.connection to accepted else accepted to pair.client.connection
        var got = 0
        val reading =
            launch {
                try {
                    val stream = to.acceptStream()
                    while (got < SIZE) {
                        val chunk =
                            stream.read(1.hours) { buffer ->
                                val n = buffer.remaining()
                                buffer.position(buffer.position() + n)
                                n
                            }
                        got += (chunk as ScopedReadResult.Data).value
                    }
                } catch (ended: QuicCloseException) {
                    // the connection ended under the read: what arrived is the answer
                }
            }
        val writing =
            launch {
                val out = BufferPool.io.allocate(SIZE.bytes)
                try {
                    repeat(SIZE) { out.writeByte(it.toByte()) }
                    out.resetForRead()
                    from.openStream().writeFully(out, 1.hours)
                } catch (ended: QuicCloseException) {
                    // the pair stopped under a write the link never carried
                } finally {
                    out.freeIfNeeded()
                }
            }
        try {
            pair.runUntil(within = BOUND) { got >= SIZE }
        } catch (notDone: IllegalStateException) {
            // the bound passed with bytes missing: what arrived is the answer
        }
        assertEquals(SIZE, got, "bytes that arrived in $BOUND; the link lost ${pair.link.counts.lostToMtu} datagrams over $carries bytes")
        writing.cancel()
        reading.cancel()
    }

    /**
     * An application that sends DATAGRAMs and nothing else, of the size its first link took: after the move every one is too
     * large until the path found its size, and too large is all it says. The room comes back in seconds, on probes of the
     * connection's own.
     */
    @Test
    fun aSenderOfDatagramsAloneGetsItsRoomBackAfterAMove() =
        VirtualPair.with(datagrams, oneWay = 40.milliseconds) { pair ->
            val accepted = pair.accept()
            val channel = pair.client.connection.coreDatagrams
            fills(pair, accepted)
            val large = payloadOf(LARGE)
            assertSame(DatagramAnswer.Queued, channel.offer(large), "the first link takes $LARGE bytes")
            moves(pair, OVER_IPV4)
            assertIs<DatagramAnswer.TooLarge>(channel.offer(large), "the moved path begins at 1200")
            var refused = 0
            val began = pair.now()
            val asking =
                launch {
                    while (channel.offer(large) !== DatagramAnswer.Queued) {
                        refused++
                        yield()
                    }
                }
            pair.runUntil(within = ROOM_BACK) { asking.isCompleted }
            val span = (pair.now() - began).nanoseconds
            val probes = pair.sent.count { it.from == End.Client && it.at >= began && it.bytes.size > SMALLEST }
            assertTrue(probes <= span.inWholeSeconds + 2, "$probes datagrams over $SMALLEST in $span, more than one a second")
            assertTrue(refused > 0)
            large.freeIfNeeded()
        }

    /**
     * A link that shrinks under a stream of DATAGRAMs: each one the queue took was sent, or is counted as too large to send, those
     * quiche held when the size fell included, and a small one sent after them arrives.
     */
    @Test
    fun aDatagramTheShrunkPathNoLongerTakesIsCountedAndHoldsNoneBack() =
        VirtualPair.with(datagrams, oneWay = 40.milliseconds) { pair ->
            val accepted = pair.accept()
            val connection = pair.client.connection
            val channel = connection.coreDatagrams
            fills(pair, accepted)
            val large = payloadOf(LARGE)
            val small = payloadOf(SMALL)
            pair.carries = 1280 - 28
            var queued = 0L
            val offering =
                launch {
                    while (true) {
                        when (channel.offer(large)) {
                            is DatagramAnswer.Queued -> queued++
                            is DatagramAnswer.TooLarge -> break
                            else -> yield()
                        }
                    }
                }
            pair.runUntil(within = BOUND) { offering.isCompleted }
            assertSame(DatagramAnswer.Queued, channel.offer(small))
            queued++
            var sizes = emptyList<Int>()
            val receiving =
                launch {
                    while (SMALL !in sizes) {
                        when (val got = accepted.coreDatagrams.receiveDatagram()) {
                            is SingleDatagramReceive.Received -> sizes = sizes + got.buffer.remaining().also { got.buffer.freeIfNeeded() }
                            else -> break
                        }
                    }
                }
            pair.runUntil(within = 1.seconds) { receiving.isCompleted }
            assertTrue(SMALL in sizes, "the small datagram arrived")
            val reading = async { connection.stats() }
            pair.runUntil { reading.isCompleted }
            val stats = assertIs<QuicStatsRead.Read>(reading.await()).stats
            val drops = stats.datagramDrops
            assertTrue(drops.unsendable > 0, "some no longer fitted: $stats")
            assertEquals(
                queued,
                stats.datagramsSent + drops.run { evicted + expiredOutgoing + unsendable },
                "every one sent or counted: $stats",
            )
            large.freeIfNeeded()
            small.freeIfNeeded()
        }

    /** The client uploads until its path found the size of its link. */
    private suspend fun CoroutineScope.fills(
        pair: VirtualPair,
        accepted: CoreConnection,
    ) {
        val channel = pair.client.connection.coreDatagrams
        val reading =
            launch {
                val stream = accepted.acceptStream()
                while (stream.read(1.hours) { buffer -> buffer.position(buffer.limit()) } is ScopedReadResult.Data) Unit
            }
        val writing =
            launch {
                val out = payloadOf(SIZE)
                try {
                    pair.client.connection
                        .openStream()
                        .writeFully(out, 1.hours)
                } finally {
                    out.freeIfNeeded()
                }
            }
        pair.runUntil(within = BOUND) { writing.isCompleted && channel.maxPayload.inWholeBytes >= LARGE }
        pair.runFor(1.seconds)
        reading.cancel()
    }

    private suspend fun CoroutineScope.moves(
        pair: VirtualPair,
        carries: Int,
    ) {
        pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork())
        pair.carries = carries
        var marks = emptyList<String>()
        val looking =
            launch {
                while (true) {
                    marks = marks(pair)
                    yield()
                }
            }
        pair.runUntil(within = 10.seconds) { "Migrated" in marks }
        looking.cancel()
    }

    private fun payloadOf(size: Int): PlatformBuffer =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private suspend fun marks(pair: VirtualPair): List<String> {
        val recorded = ArrayList<TraceEvent>()
        pair.client.connection.dumpFlight(TraceSink { recorded += it })
        return recorded.filterIsInstance<TraceEvent.PathState>().map { it.phase }
    }

    private companion object {
        /** What an interface of 1440 bytes carries of UDP payload. */
        const val OVER_IPV4 = 1440 - 28
        const val OVER_IPV6 = 1440 - 48
        const val SIZE = 1024 * 1024
        val BOUND = 10.seconds

        /** Three probes each at 1452 and, where those are lost, one at 1326 and so on, one a second. */
        val ROOM_BACK = 30.seconds
        const val SMALLEST = 1200

        /** DATAGRAM payloads: one that only a packet over 1200 bytes carries, and one that every packet does. */
        const val LARGE = 1300
        const val SMALL = 100

        val datagrams = coreTestOptions.sizedBy(DatagramSize.Probed).withDatagrams(DatagramSupport.Enabled(DatagramOptions.Default))
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
    }
}

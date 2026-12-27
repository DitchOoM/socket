package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Resettable
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.freeIfData
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.search.SearchBreadth
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A frame that comes again changes nothing (RFC 9000 §13.3, §19.15). The link loses no datagram but holds many back for longer than
 * either end waits before it calls them lost, so each end sends their frames again and the other receives them twice: new ids,
 * retirements, stream data and ends, resets, limits. Meanwhile the client moves, and each move uses one id of the peer's and retires another.
 */
class RepeatedFramesVirtualTests {
    @Test
    fun framesThatComeAgainWhileTheClientMovesChangeNothing() {
        val wrong = ArrayList<String>()
        var repeats = 0L
        var moved = 0
        for (seed in BREADTH.of(SEEDS)) {
            val server = CountedLosses()
            // With few ids a new one is used, and retired, before the copy of it that was held arrives.
            val options = OPTIONS.withActiveConnectionIdLimit(ID_LIMITS[(seed % ID_LIMITS.size).toInt()])
            VirtualPair.with(options, serverApi = { server.over(it) }, linkSeed = seed) { pair ->
                val streams = Streams(pair, this)
                pair.runFor(1.seconds)
                val spare = pair.clientSpareIds()
                pair.link.both { delay(HELD, HELD_FOR) }
                for (move in 1..MOVES) {
                    streams.open(move)
                    // Optional: with no spare id yet it is let pass, where a required one would end the connection in a silence.
                    pair.client.parts.migrate(ANY, RttPrior.CONFIGURED, pair.freshNetwork(), need = Need.Optional)
                    pair.runFor(BETWEEN)
                    if (pair.client.connection.end() !is EdgeEnd.Open) break
                }
                pair.link.both { }
                pair.runFor(QUIET)
                when (val end = pair.client.connection.end()) {
                    is EdgeEnd.Open -> {
                        if (pair.clientSpareIds() != spare) wrong += "seed $seed: $spare spare ids, then ${pair.clientSpareIds()}"
                        if (streams.accepted != MOVES) wrong += "seed $seed: $MOVES streams opened, ${streams.accepted} accepted"
                    }
                    is EdgeEnd.Ended -> wrong += "seed $seed: the connection ended, ${end.end}"
                }
                for ((id, from) in pair.receivedAtServer.idsByAddress()) wrong += "seed $seed: the client used id $id from ports $from"
                assertEquals(0L, pair.link.counts.lost, "the link lost a datagram")
                repeats += server.lost
                moved +=
                    pair.receivedAtServer
                        .map { it.address.port }
                        .distinct()
                        .size - 1
            }
        }
        assertEquals(emptyList(), wrong)
        assertTrue(repeats > BREADTH.count * MOVES, "the server sent the frames of only $repeats packets again")
        assertTrue(moved > BREADTH.count * MOVES / 2, "the client used only $moved new addresses")
    }

    /**
     * The ids of short header packets that came from more than one client address, which RFC 9000 §9.5 forbids the end that moves, and
     * those addresses' ports. A server left without a spare id may answer a moved client with the one it has: it is not asked.
     */
    private fun List<VirtualPair.Hop>.idsByAddress(): Map<String, Set<Int>> =
        filter { it.bytes[0].toInt() and LONG_HEADER == 0 }
            .groupBy({ it.bytes.copyOfRange(1, 1 + QUIC_ISSUED_CONN_ID_LEN).toHexString() }, { it.address.port })
            .mapValues { it.value.toSet() }
            .filterValues { it.size > 1 }

    /** Streams of the client's, which the server answers and ends, or, every other one, resets both ways. */
    private class Streams(
        private val pair: VirtualPair,
        private val scope: CoroutineScope,
    ) {
        var accepted = 0
            private set

        init {
            scope.launch {
                // The accept loop ends with the connection.
                // swallowed-cause-ok: how the connection ended is asserted at the client
                runCatching {
                    val server = pair.accept()
                    while (true) {
                        val stream = server.acceptStream()
                        val answers = accepted++ % 2 == 0
                        scope.launch {
                            // swallowed-cause-ok: how the connection ended is asserted at the client
                            runCatching {
                                stream.read(WAIT).freeIfData()
                                if (answers) {
                                    stream.writeAvailableAndFree(payload(), WAIT)
                                    (stream as OwnedHalfCloseable).finishWriting()
                                } else {
                                    (stream as Resettable).reset(RESET_CODE)
                                }
                            }
                        }
                    }
                }
            }
        }

        fun open(move: Int) {
            scope.launch {
                // swallowed-cause-ok: a reset stream's calls end by an exception, one of its two ways to go
                runCatching {
                    val stream = pair.client.connection.openStream()
                    stream.writeAvailableAndFree(payload(), WAIT)
                    if (move % 2 == 0) (stream as OwnedHalfCloseable).finishWriting()
                    while (stream.read(WAIT).also { it.freeIfData() }.fold({ true }, { false })) {
                        Unit
                    }
                    stream.close()
                }
            }
        }

        private fun payload(): PlatformBuffer =
            BufferPool.io.allocate(PAYLOAD.bytes).apply {
                repeat(PAYLOAD) { writeByte(it.toByte()) }
                resetForRead()
            }
    }

    /** The server's quiche, asked how many packets it called lost: on a link that loses none, all of them arrived as well. */
    private class CountedLosses {
        var lost = 0L
            private set

        fun over(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connRecv(
                    conn: QuicheConn,
                    buf: Long,
                    bufLen: Int,
                    recvInfo: QuicheRecvInfo,
                ): Int {
                    lost = inner.connStats(conn)?.lost ?: lost
                    return inner.connRecv(conn, buf, bufLen, recvInfo)
                }
            }
    }

    private companion object {
        /**
         * The link's draws, those known to have ended a connection first: 15 and 4 took a repeated id for a new one (15 with an id limit
         * of 2), 2992, 5305 and 5527 left the server's active path without an id when the ids of two paths were retired together, and
         * in 847 an id sent again asked for its own retirement. A slow host runs the first three.
         */
        val FIRST = listOf(15L, 4L, 2992L, 5305L, 5527L, 847L, 7L, 16L, 21L, 22L)
        val SEEDS = FIRST + (1L..24L).filter { it !in FIRST }
        val BREADTH = SearchBreadth.of(onDesktop = 28, onSlowHost = 3)
        const val MOVES = 12
        const val HELD = 0.3
        const val PAYLOAD = 200
        const val RESET_CODE = 7L
        const val LONG_HEADER = 0x80
        val ID_LIMITS = listOf(2L, 3L, 8L)
        val HELD_FOR = 1_500.milliseconds
        val BETWEEN = 500.milliseconds
        val QUIET = 20.seconds
        val WAIT = 5.seconds
        val ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0L)
        val OPTIONS =
            QuicOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withPmtuDiscovery(PmtuDiscovery.Off)
    }
}

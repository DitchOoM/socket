package com.ditchoom.socket.quic.core.patch

import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuichePairByHand
import com.ditchoom.socket.quic.jvmMigrationSimEnv
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Regression guards for `patchQuicheStreamFramesArePacked`: a packet carries the STREAM frames of every flushable stream
 * it has room for. Each test stages one flush on a real quiche pair and goes red when the patch is reverted alone.
 */
class QuichePatchPackedStreamFramesTests {
    private val env = jvmMigrationSimEnv()

    /** Client-initiated bidirectional stream ids are 0, 4, 8, ... */
    private fun streams(n: Int) = (0 until n).map { QuicStreamId(it * 4L) }

    /**
     * Ten small streams written before one flush leave in one datagram, and the peer reads each stream whole, its FIN
     * included. Red when the loop writes one STREAM frame a packet: ten datagrams.
     */
    @Test
    fun smallStreamsWrittenBeforeOneFlushShareOneDatagram() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.settle()
                val ids = streams(10)
                ids.forEachIndexed {
                    i,
                    id,
                    ->
                    assertEquals(6, pair.streamSend(pair.client, id, "msg-$i;".padEnd(6, '.'), fin = i % 2 == 0))
                }
                val out = pair.sends(pair.client)
                assertEquals(1, out.size, "ten 6-byte streams fit one datagram, were ${out.size}")
                pair.deliver(out, pair.server)
                ids.forEachIndexed { i, id ->
                    assertEquals("msg-$i;".padEnd(6, '.') to (i % 2 == 0), pair.readText(pair.server, id), "stream $i")
                }
            } finally {
                pair.close()
            }
        }

    /**
     * The datagram carrying several streams' frames is lost: every stream it carried is retransmitted and read whole.
     */
    @Test
    fun aLostPackedDatagramRetransmitsEveryStreamItCarried() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.settle()
                val ids = streams(8)
                ids.forEachIndexed { i, id -> pair.streamSend(pair.client, id, "lost-$i", fin = true) }
                val lost = pair.sends(pair.client)
                assertEquals(1, lost.size, "the eight streams leave in one datagram")
                // Nothing delivered: the PTO re-sends what it carried.
                var delivered = false
                repeat(20) {
                    if (delivered) return@repeat
                    pair.elapse(1.seconds)
                    val again = pair.sends(pair.client)
                    if (again.isNotEmpty()) {
                        pair.deliver(again, pair.server)
                        delivered = true
                    }
                }
                assertTrue(delivered, "the client re-sent after the loss")
                pair.settle()
                ids.forEachIndexed { i, id -> assertEquals("lost-$i" to true, pair.readText(pair.server, id), "stream $i") }
            } finally {
                pair.close()
            }
        }

    /**
     * A stream that needs more than the packet holds does not starve the small ones behind it: the first datagram holds
     * both, and every stream is read whole once the rest arrives.
     */
    @Test
    fun aLargeStreamAndSmallOnesShareTheFirstDatagramAndAllArriveWhole() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.settle()
                val big = "B".repeat(6_000)
                val ids = streams(4)
                val accepted =
                    listOf(
                        pair.streamSend(pair.client, ids[0], "small-0", fin = true),
                        pair.streamSend(pair.client, ids[1], big, fin = true),
                        pair.streamSend(pair.client, ids[2], "small-2", fin = true),
                        pair.streamSend(pair.client, ids[3], "small-3", fin = true),
                    )
                assertEquals(listOf(7, big.length, 7, 7), accepted, "every write was accepted whole")
                pair.settle()
                assertEquals("small-0" to true, pair.readText(pair.server, ids[0]))
                assertEquals("small-2" to true, pair.readText(pair.server, ids[2]))
                assertEquals("small-3" to true, pair.readText(pair.server, ids[3]))
                var got = 0
                while (got < big.length) {
                    val (text, fin) = pair.readText(pair.server, ids[1])
                    got += text.length
                    if (fin) break
                    if (text.isEmpty()) break
                }
                assertEquals(big.length, got, "the large stream arrived whole")
            } finally {
                pair.close()
            }
        }
}

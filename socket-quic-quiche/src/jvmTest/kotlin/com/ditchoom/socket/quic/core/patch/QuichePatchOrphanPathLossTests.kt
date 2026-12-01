package com.ditchoom.socket.quic.core.patch

import com.ditchoom.socket.quic.DEFAULT_PATH_LATENCY
import com.ditchoom.socket.quic.MigrateOutcome
import com.ditchoom.socket.quic.ProbeOutcome
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuichePairByHand
import com.ditchoom.socket.quic.jvmMigrationSimEnv
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Regression guard for the quiche patch that lets an ACK acknowledging nothing a path sent still declare that path's
 * packets lost. It stages one wire order on a real quiche pair and goes red when that patch is reverted alone.
 */
class QuichePatchOrphanPathLossTests {
    private val env = jvmMigrationSimEnv()

    /**
     * Stream data sent once on the path the client left, and never delivered, is resent once the server acknowledges
     * packets the client sent on the new path.
     *
     * Packet numbers are per space, not per path, so an ACK for a later packet sent on the new path proves the old
     * path's earlier packets are late. The ACK acknowledges nothing the old path sent; without the patch that path's
     * `largest_acked_packet` never advances, its packets sit in flight, and the stream stalls at their offset while the
     * connection stays healthy.
     *
     * Staged here exactly: the old path's datagrams are dropped, the client migrates, and only the new path carries
     * traffic both ways from then on.
     */
    @Test
    fun dataSentOnTheLeftPathIsResentOnceANewPathPacketIsAcknowledged() =
        runTest {
            val pair = QuichePairByHand.open(env)
            try {
                val oldPath = 0
                val newPath = 1
                val stream = QuicStreamId(0)

                fun on(endpoint: Int): (QuichePairByHand.Datagram) -> Boolean = { it.clientEndpoint == endpoint }

                pair.exchange(DEFAULT_PATH_LATENCY, on(oldPath))
                pair.issueSpareCids(pair.server)
                pair.issueSpareCids(pair.client)
                pair.exchange(DEFAULT_PATH_LATENCY, on(oldPath))

                // The old path goes dark: what the client sends on it is sent once and never arrives.
                val chunks = (0 until IN_FLIGHT_CHUNKS).map { "chunk-${it.toString().padStart(3, '0')};" }
                chunks.forEach { chunk ->
                    assertEquals(chunk.length, pair.streamSend(pair.client, stream, chunk, fin = false))
                    val datagrams = pair.sends(pair.client)
                    assertTrue(datagrams.all { it.clientEndpoint == oldPath }, "the lost data must leave on the old path")
                    pair.elapse(CHUNK_INTERVAL)
                }

                assertIs<ProbeOutcome.Probed>(pair.probe(newPath), "the new path must be probed")
                pair.exchange(DEFAULT_PATH_LATENCY, on(newPath))
                assertIs<MigrateOutcome.Migrated>(pair.migrate(newPath), "the client must move onto the validated path")

                // A later packet on the new path is acknowledged: the ACK names nothing the old path sent.
                val tail = "tail;"
                assertEquals(tail.length, pair.streamSend(pair.client, stream, tail, fin = false))
                val expected = chunks.joinToString("") + tail
                var received = ""
                var waited = 0.milliseconds
                while (received.length < expected.length && waited < DELIVERY_BOUND) {
                    pair.exchange(DEFAULT_PATH_LATENCY, on(newPath))
                    received += pair.readText(pair.server, stream).first
                    pair.elapse(DELIVERY_STEP)
                    waited += DELIVERY_STEP
                }
                assertEquals(
                    expected,
                    received,
                    "the server must read every byte the client wrote within $DELIVERY_BOUND of the migration; it read " +
                        "${received.length} of ${expected.length} bytes. Client path table: ${pair.pathTable(pair.client)}",
                )
            } finally {
                pair.close()
            }
        }
}

private val CHUNK_INTERVAL = 10.milliseconds

private val DELIVERY_BOUND = 10.seconds

private val DELIVERY_STEP = 250.milliseconds

/** Stream writes the old path holds in flight, each its own packet. */
private const val IN_FLIGHT_CHUNKS = 24

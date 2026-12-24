@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.cinterop.quiche.quiche_conn_max_send_udp_payload_size
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.cinterop.toCPointer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Regression guard for `0085-moved-path-probes-its-size`: what quiche's recovery counts in once a size search is over. quiche tells it as
 * `quiche_conn_max_send_udp_payload_size`, which no binding of ours has; cinterop does.
 */
abstract class SearchEndSizeTestSuite {
    internal abstract fun simEnv(): MigrationSimEnv

    /**
     * An upload moves from a link of 8972 bytes to one of [ETHERNET], which loses every probe of 8972: the search ends with a lost probe that
     * changes no size. Red while recovery kept the size of that probe.
     */
    @Test
    fun aSearchThatEndsWithALostProbeLeavesRecoveryAtThePathsSize() =
        recordedTest {
            for (recovery in listOf(CongestionControl.Cubic(), CongestionControl.Bbr2)) {
                val options = migrationSimOptions().withCongestionControl(recovery).withPmtuDiscovery(PmtuDiscovery.Probing)
                val ceilings = listOf(QuicRole.Client, QuicRole.Server).associateWith { ReceiveCeiling.OfPath(JUMBO) }
                val pair = QuichePairByHand.open(simEnv(), options, ceilings = ceilings)
                try {
                    val link = Link(pair)
                    link.untilIdle()
                    link.uploads()
                    assertEquals(JUMBO, pair.recoverySize(), "$recovery: the first path")
                    pair.issueSpareCids(pair.server)
                    pair.issueSpareCids(pair.client)
                    link.untilIdle()
                    link.carries = ETHERNET
                    assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
                    link.untilIdle()
                    assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
                    link.lost = 0
                    link.uploads()
                    assertEquals(PROBES_LOST, link.lost, "$recovery: lost probes of the ceiling")
                    assertEquals(CONFIGURED.toLong(), pair.activePath(pair.client).pmtu, "$recovery: the size found")
                    assertEquals(CONFIGURED, pair.recoverySize(), "$recovery: the size recovery counts in")
                } finally {
                    pair.close()
                }
            }
        }

    /**
     * The path moved onto carries 1452 bytes and is asked for 8972 when the connection moves back: nothing is asked of a path that does not
     * carry the connection, and its recovery counts in what it carries, also once a PATH_CHALLENGE went out on it. Red while the probe's size
     * stayed. quiche tells the size of the active path alone, so each reading is made as the connection is put back on it, before it sends.
     */
    @Test
    fun aSearchAMoveInterruptsLeavesRecoveryAtThePathsSize() =
        recordedTest {
            for (recovery in listOf(CongestionControl.Cubic(), CongestionControl.Bbr2)) {
                val options = migrationSimOptions().withCongestionControl(recovery).withPmtuDiscovery(PmtuDiscovery.Probing)
                val ceilings = listOf(QuicRole.Client, QuicRole.Server).associateWith { ReceiveCeiling.OfPath(JUMBO) }
                val pair = QuichePairByHand.open(simEnv(), options, ceilings = ceilings)
                try {
                    val link = Link(pair)
                    link.untilIdle()
                    link.uploads()
                    pair.issueSpareCids(pair.server)
                    pair.issueSpareCids(pair.client)
                    link.untilIdle()
                    link.carries = ETHERNET
                    assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
                    link.untilIdle()
                    assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
                    link.uploadsUntil { pair.activePath(pair.client).pmtu == CONFIGURED.toLong() && pair.recoverySize() == JUMBO }

                    assertIs<MigrateOutcome.Migrated>(pair.migrate(FIRST))
                    assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
                    assertEquals(CONFIGURED, pair.recoverySize(), "$recovery: as the move interrupted the search")

                    assertIs<MigrateOutcome.Migrated>(pair.migrate(FIRST))
                    link.carries = Int.MAX_VALUE
                    link.untilIdle()
                    assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
                    link.untilIdle()
                    assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
                    assertEquals(CONFIGURED, pair.recoverySize(), "$recovery: once the path was challenged")
                } finally {
                    pair.close()
                }
            }
        }

    private fun QuichePairByHand.recoverySize(): Int =
        onClock(client) { quiche_conn_max_send_udp_payload_size(client.handle.toCPointer()) }.toInt()

    /** [ONE_WAY] each way; a datagram over [carries] bytes is lost, as DF makes it. */
    private class Link(
        private val pair: QuichePairByHand,
    ) {
        var carries = Int.MAX_VALUE
        var lost = 0
        private var stream = 0L

        private fun carry(
            from: QuicheConn,
            to: QuicheConn,
        ): Boolean {
            val sent = pair.sends(from)
            pair.elapse(ONE_WAY)
            val (kept, tooLarge) = sent.partition { it.bytes.size <= carries }
            if (from == pair.client) lost += tooLarge.size
            pair.deliver(kept, to)
            return sent.isNotEmpty()
        }

        private fun round(): Boolean {
            val up = carry(pair.client, pair.server)
            return carry(pair.server, pair.client) || up
        }

        fun untilIdle() {
            repeat(ROUNDS) { if (!round()) return }
            error("the pair was still exchanging datagrams after $ROUNDS rounds")
        }

        /** The client writes [BULK] bytes on a stream of its own, and all of them arrive. */
        fun uploads() {
            val id = QuicStreamId(stream)
            stream += 4
            var left = BULK
            var read = 0
            repeat(ROUNDS) {
                if (read == BULK) return@repeat
                if (left > 0) left -= pair.streamSend(pair.client, id, "x".repeat(minOf(left, CHUNK)), fin = false).coerceAtLeast(0)
                round()
                read += pair.readAll(pair.server, id).first
            }
            assertTrue(read == BULK, "$read bytes of $BULK arrived")
            untilIdle()
        }

        /** The client writes on a stream of its own until [there], which is asked after each of its flights left. */
        fun uploadsUntil(there: () -> Boolean) {
            val id = QuicStreamId(stream)
            stream += 4
            repeat(ROUNDS) {
                if (there()) return
                pair.streamSend(pair.client, id, "x".repeat(CHUNK), fin = false)
                carry(pair.client, pair.server)
                if (there()) return
                pair.readAll(pair.server, id)
                carry(pair.server, pair.client)
            }
            error("the search never came there in $ROUNDS rounds")
        }
    }

    private companion object {
        val ONE_WAY = 40.milliseconds
        const val FIRST = 0
        const val MOVED_TO = 1
        const val ROUNDS = 2000
        const val BULK = 1024 * 1024
        const val CHUNK = 64 * 1024
        const val JUMBO = 8972
        const val ETHERNET = 1472
        const val CONFIGURED = 1452
        const val PROBES_LOST = 3
    }
}

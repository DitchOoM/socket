package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Regression guard for upstream c99613b6 (quiche 0.30.1, "recovery: Update max send payload size when receiving peer TPs"), which replaced our patch 0110, on a real quiche pair under both recovery
 * implementations, with path MTU discovery off (the default, where a path sends at the options' size): an endpoint that says
 * it receives less than the other sends, in its `max_udp_payload_size` (RFC 9000 section 18.2), is sent no larger datagram
 * on any path, also on a path made after its transport parameters came. Red without that commit: the first path keeps to the
 * limit, a path the client moves onto, or the server makes for the client's new address, sends at the options' size.
 */
class QuichePatchPeerPayloadLimitTests {
    private val env = jvmMigrationSimEnv()

    private val recoveries = listOf(CongestionControl.Cubic(), CongestionControl.Bbr2)

    @Test
    fun aPathTheClientMovesOntoSendsNoMoreThanTheServerReceives() = afterAMove { it.client }

    @Test
    fun aPathTheServerMakesForTheClientsNewAddressSendsNoMoreThanTheClientReceives() = afterAMove { it.server }

    private fun afterAMove(sender: (QuichePairByHand) -> com.ditchoom.quic.quiche.QuicheConn) =
        recordedTest {
            for (recovery in recoveries) {
                val options = migrationSimOptions().withCongestionControl(recovery)
                val pair =
                    QuichePairByHand.open(
                        env,
                        options,
                        ceilings = listOf(QuicRole.Client, QuicRole.Server).associateWith { ReceiveCeiling.OfPath(LIMIT) },
                    )
                try {
                    pair.settle()
                    assertEquals(LIMIT.toLong(), pair.firstPath(sender(pair)).pmtu, "$recovery: the first path keeps to the limit")
                    pair.issueSpareCids(pair.server)
                    pair.issueSpareCids(pair.client)
                    pair.settle()
                    assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
                    pair.exchange(ONE_WAY) { true }
                    assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
                    // The server follows the client onto the new address with the first data that comes from it.
                    assertTrue(
                        pair.streamSend(pair.client, QuicStreamId(0), "data", fin = false) > 0,
                        "$recovery: the client has data to send",
                    )
                    pair.exchange(ONE_WAY) { true }
                    assertEquals(1L, pair.activePathIndex(sender(pair)), "$recovery: the later path is the one in use")
                    val size = pair.activePath(sender(pair)).pmtu
                    assertTrue(size <= LIMIT, "$recovery: the later path sends $size bytes to a peer that receives $LIMIT")
                } finally {
                    pair.close()
                }
            }
        }

    private companion object {
        /** Under the options' send size of 1452, above the 1200 every path may send. */
        const val LIMIT = 1300
        const val MOVED_TO = 1
        val ONE_WAY = 40.milliseconds
    }
}

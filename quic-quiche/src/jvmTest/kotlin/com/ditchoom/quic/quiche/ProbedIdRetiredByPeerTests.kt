package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The server's Retire Prior To retires the id a client probed a new path on, before the client migrates there. A real
 * quiche pair.
 */
class ProbedIdRetiredByPeerTests {
    private val env = jvmMigrationSimEnv()

    /**
     * quiche retires the probed id itself and relinks the path to a spare, so the migration lands on that spare: the id
     * the probe named is already gone (a retire of it is refused), the connection carries on over the new path, and once
     * the left path's id is retired every id the client holds but the one in use is spare.
     */
    @Test
    fun aProbedPathWhoseIdThePeerRetiredMigratesOnASpareAndNoIdIsLeftLinkedToNoPath() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.handshakeUpToTheClientsFinished(ONE_WAY)
                pair.exchange(ONE_WAY) { true }
                pair.issueSpareCids(pair.server)
                pair.issueSpareCids(pair.client)
                pair.exchange(ONE_WAY) { true }
                val held = pair.spareDcids(pair.client) + 1
                assertEquals(ID_LIMIT, held, "the client holds as many ids as its limit")

                val probed = assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO), "a spare id is held for the probe")
                assertEquals(PROBED_ID, probed.dcidSeq, "the probe took the lowest spare")
                pair.exchange(ONE_WAY) { true }
                val validated = pair.pathEvents(pair.client)
                assertTrue("Validated(endpoint $MOVED_TO)" in validated, "the new path validated: $validated")

                // Retire Prior To passes the original path's id, then the probed one: quiche relinks each path to its
                // lowest spare, the original path to LEFT_ID and the probed path to LANDED_ID.
                pair.issueCid(pair.server)
                pair.issueCid(pair.server)
                pair.exchange(ONE_WAY) { true }

                val moved = assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO), "paths: ${pair.pathTable(pair.client)}")
                assertEquals(LANDED_ID, moved.dcidSeq, "quiche migrated on another id than the spare it relinked the probed path to")
                assertEquals(QUICHE_ERR_INVALID_STATE, pair.retireDcid(probed.dcidSeq), "the probed id was still held")

                val stream = QuicStreamId(0)
                pair.streamSend(pair.client, stream, "x".repeat(SENT), fin = true)
                pair.exchange(ONE_WAY) { it.clientEndpoint == MOVED_TO }
                assertEquals(SENT to true, pair.readAll(pair.server, stream), "the new path carries the connection")

                assertEquals(0, pair.retireDcid(LEFT_ID), "the left path's id is retired")
                pair.exchange(ONE_WAY) { it.clientEndpoint == MOVED_TO }
                pair.issueSpareCids(pair.server)
                pair.exchange(ONE_WAY) { it.clientEndpoint == MOVED_TO }
                assertEquals(
                    ID_LIMIT - 1,
                    pair.spareDcids(pair.client),
                    "an id is linked to no path: ${pair.pathTable(pair.client)}",
                )
                assertEquals("open", pair.closed(pair.client))
                assertEquals("open", pair.closed(pair.server))
            } finally {
                pair.close()
            }
        }

    private companion object {
        const val MOVED_TO = 1
        const val SENT = 100
        const val ID_LIMIT = 8L
        const val PROBED_ID = 1L
        const val LEFT_ID = 2L
        const val LANDED_ID = 3L
        val ONE_WAY = 30.milliseconds
    }
}

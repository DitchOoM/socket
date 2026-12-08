package com.ditchoom.socket.quic.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.quic.DEFAULT_PATH_LATENCY
import com.ditchoom.socket.quic.MigrateOutcome
import com.ditchoom.socket.quic.ProbeOutcome
import com.ditchoom.socket.quic.QuichePairByHand
import com.ditchoom.socket.quic.SystemEntropy
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.testDriverActions
import com.ditchoom.socket.quic.jvmMigrationSimEnv
import com.ditchoom.socket.quic.migrationSimOptions
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A client's push-out of its own ids on a real quiche pair, the client's quiche moved by hand as the core moves it. */
class OwnIdsPairTests {
    private val env = jvmMigrationSimEnv()

    /**
     * Limit 2: the landing leaves no id of ours spare, the push asks for id 0 (Retire Prior To 1), and the peer retires
     * what it was asked for. The landing is read before the server has seen the client move.
     */
    @Test
    fun aLandingAtALimitOfTwoPushesTheLeftPathsIdOutAndThePeerRetiresIt() =
        recordedTest {
            val pair = opened(limit = 2L)
            val own = ownIds(pair)
            try {
                land(pair, endpoint = 1)
                own.landed()
                assertEquals(Push.Pushed, own.took())
                assertEquals(PUSHED, pair.activeScids(pair.client), "the push is the third id, Retire Prior To asking for id 0")
                pair.exchange(DEFAULT_PATH_LATENCY) { true }
                assertTrue(pair.activeScids(pair.client) < PUSHED, "the peer never retired what Retire Prior To asked for")
                assertEquals(QuichePairByHand.Ending.Open, pair.ending(pair.server), pair.closed(pair.server))
            } finally {
                own.free()
                pair.close()
            }
        }

    private suspend fun opened(limit: Long): QuichePairByHand {
        val pair = QuichePairByHand.open(env, migrationSimOptions().copy(activeConnectionIdLimit = limit))
        pair.handshakeUpToTheClientsFinished()
        pair.exchange(DEFAULT_PATH_LATENCY) { true }
        pair.issueSpareCids(pair.server)
        pair.issueSpareCids(pair.client)
        pair.exchange(DEFAULT_PATH_LATENCY) { true }
        return pair
    }

    private fun ownIds(pair: QuichePairByHand) =
        OwnIds(
            QuicheConnRef(env.api, pair.client),
            IdIssuer(BufferFactory.Default, testDriverActions()),
            SystemEntropy.shared,
            BufferFactory.Default,
        )

    /** The client probes the path from [endpoint], it validates, and the client migrates there. */
    private fun land(
        pair: QuichePairByHand,
        endpoint: Int,
    ) {
        assertIs<ProbeOutcome.Probed>(pair.probe(endpoint), pair.pathTable(pair.client))
        pair.exchange(DEFAULT_PATH_LATENCY) { it.clientEndpoint == endpoint }
        val events = pair.pathEvents(pair.client)
        assertTrue("Validated(endpoint $endpoint)" in events, "the probe validated: $events")
        assertIs<MigrateOutcome.Migrated>(pair.migrate(endpoint))
    }

    private companion object {
        const val PUSHED = 3
    }
}

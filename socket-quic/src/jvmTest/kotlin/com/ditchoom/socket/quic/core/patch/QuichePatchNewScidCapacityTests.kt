package com.ditchoom.socket.quic.core.patch

import com.ditchoom.socket.quic.DEFAULT_PATH_LATENCY
import com.ditchoom.socket.quic.OwnIdRoom
import com.ditchoom.socket.quic.QuichePairByHand
import com.ditchoom.socket.quic.jvmMigrationSimEnv
import com.ditchoom.socket.quic.migrationSimOptions
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression guards for `patchQuicheNewScidChecksCapacityFirst`: a source id quiche refuses at its capacity (`2 * limit
 * - 1` of ours, the peer owing retirements) raises no Retire Prior To. A real quiche pair whose ends allow two ids.
 */
class QuichePatchNewScidCapacityTests {
    private val env = jvmMigrationSimEnv()

    /** Refused at capacity, the id leaves the lowest id Retire Prior To asks for next where it was. */
    @Test
    fun anIdRefusedAtCapacityRaisesNoRetirePriorTo() =
        recordedTest {
            val pair = full()
            try {
                assertEquals(1L, lowest(pair), "the push asked for id 0")
                assertTrue(pair.newScid(pair.client, retireIfNeeded = true) < 0, "quiche holds three ids, its capacity")
                assertEquals(1L, lowest(pair), "the refused id raised Retire Prior To past id 1")
            } finally {
                pair.close()
            }
        }

    /**
     * Two refusals at capacity before the peer's retirement arrives: Retire Prior To would pass every id the client holds,
     * the NEW_CONNECTION_ID still to go out would carry a Retire Prior To above its own sequence, and the peer's
     * RETIRE_CONNECTION_ID would find no id usable. Both ends stay open.
     */
    @Test
    fun twoIdsRefusedAtCapacityLeaveBothEndsOpenOnceThePeerRetires() =
        recordedTest {
            val pair = full()
            try {
                repeat(2) { assertTrue(pair.newScid(pair.client, retireIfNeeded = true) < 0) }
                pair.exchange(DEFAULT_PATH_LATENCY) { true }
                assertEquals(QuichePairByHand.Ending.Open, pair.ending(pair.client), pair.closed(pair.client))
                assertEquals(QuichePairByHand.Ending.Open, pair.ending(pair.server), pair.closed(pair.server))
                assertEquals(2, pair.activeScids(pair.client), "the peer retired id 0 as asked")
            } finally {
                pair.close()
            }
        }

    /** A pair whose client pushed id 0 out (Retire Prior To 1) and holds three ids, the peer's retirement not yet in. */
    private suspend fun full(): QuichePairByHand {
        val pair = QuichePairByHand.open(env, migrationSimOptions().copy(activeConnectionIdLimit = LIMIT))
        pair.handshakeUpToTheClientsFinished()
        pair.exchange(DEFAULT_PATH_LATENCY) { true }
        pair.issueSpareCids(pair.client)
        pair.exchange(DEFAULT_PATH_LATENCY) { true }
        pair.issueCid(pair.client)
        assertEquals(OwnIdRoom.Full, pair.ownIds(pair.client).room, "three ids, the capacity at a limit of two")
        return pair
    }

    private fun lowest(pair: QuichePairByHand): Long = (pair.ownIds(pair.client).bits ushr SEQ_SHIFT) and SEQ_MASK

    private companion object {
        const val LIMIT = 2L
        const val SEQ_SHIFT = 20
        const val SEQ_MASK = (1L shl 20) - 1
    }
}

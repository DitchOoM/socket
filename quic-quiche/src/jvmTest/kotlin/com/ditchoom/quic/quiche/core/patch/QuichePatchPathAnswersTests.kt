package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.PATH_ANSWERED_TO
import com.ditchoom.quic.quiche.PATH_NEXT_NUMBER
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.quic.quiche.migrationSimOptions
import com.ditchoom.quic.tuning.CongestionControl
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Whether an acknowledgement is for a packet sent after a moment (`quiche_conn_path_answers`, patched in by `multipath/0217-path-answers-ffi.patch`),
 * on a real quiche pair, under both recovery implementations the patch edits.
 */
class QuichePatchPathAnswersTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun anAcknowledgementIsToldFromOneOfAPacketSentSinceUnderCubic() = recordedTest { lateAndNew(CongestionControl.Cubic()) }

    @Test
    fun anAcknowledgementIsToldFromOneOfAPacketSentSinceUnderBbr2() = recordedTest { lateAndNew(CongestionControl.Bbr2) }

    /** A packet delivered only after the moment answers nothing sent since; the next one does. Before it the client only acknowledged, and a lot. */
    private suspend fun lateAndNew(cc: CongestionControl) {
        val pair = open(cc)
        try {
            val stream = QuicStreamId(0)
            assertEquals(1, pair.streamSend(pair.client, stream, "?", fin = false))
            pair.exchange(DEFAULT_PATH_LATENCY) { true }
            val replied = pair.streamSend(pair.server, stream, "r".repeat(REPLY_BYTES), fin = false)
            assertTrue(replied > SEVERAL_PACKETS, "precondition: the client has a lot to acknowledge, $replied bytes")
            pair.exchange(DEFAULT_PATH_LATENCY) { true }

            pair.ping(pair.client)
            val late = pair.sends(pair.client)
            val moment = pair.pathAnswers(pair.client, PATH_NEXT_NUMBER)
            pair.elapse(DEFAULT_PATH_LATENCY * 2)
            pair.deliver(late, pair.server)
            pair.elapse(DEFAULT_PATH_LATENCY)
            val before = pair.pathAnswers(pair.client, PATH_ANSWERED_TO)
            pair.deliver(pair.sends(pair.server), pair.client)
            val answered = pair.pathAnswers(pair.client, PATH_ANSWERED_TO)
            assertTrue(answered > before, "precondition: the late packet was acknowledged")
            assertTrue(answered <= moment, "a packet sent before the moment passes for one sent since: $answered, sent up to $moment")

            pair.ping(pair.client)
            pair.exchange(DEFAULT_PATH_LATENCY) { true }
            val now = pair.pathAnswers(pair.client, PATH_ANSWERED_TO)
            assertTrue(now > moment, "the acknowledgement of a packet sent since is not told: $now, sent up to $moment")
        } finally {
            pair.close()
        }
    }

    @Test
    fun anotherPathsPacketIsNoAnswerOfThePathThatCarriesUnderCubic() = recordedTest { anotherPaths(CongestionControl.Cubic()) }

    @Test
    fun anotherPathsPacketIsNoAnswerOfThePathThatCarriesUnderBbr2() = recordedTest { anotherPaths(CongestionControl.Bbr2) }

    /** What the client sends on the path that carries is lost, and the probe of another path, a later packet, is acknowledged. */
    private suspend fun anotherPaths(cc: CongestionControl) {
        val pair = open(cc)
        try {
            pair.ping(pair.client)
            assertEquals(listOf(0), pair.sends(pair.client).map { it.clientEndpoint }, "precondition: lost on the path that carries")
            val moment = pair.pathAnswers(pair.client, PATH_NEXT_NUMBER)
            assertIs<ProbeOutcome.Probed>(pair.probe(1))
            val probes = pair.sendsFrom(1)
            assertTrue(probes.isNotEmpty(), "precondition: the other path is probed")
            pair.elapse(DEFAULT_PATH_LATENCY)
            pair.deliver(probes, pair.server)
            pair.deliver(pair.sends(pair.server), pair.client)
            assertTrue("Validated(endpoint 1)" in pair.pathEvents(pair.client), "precondition: the probe was answered")
            val answered = pair.pathAnswers(pair.client, PATH_ANSWERED_TO)
            assertTrue(
                answered <= moment,
                "another path's packet passes for an answer of the path that carries: $answered, sent up to $moment",
            )
        } finally {
            pair.close()
        }
    }

    /**
     * Asked for what leaves from a new path alone, quiche writes its probe and nothing of the path that carries, whose ping and whose probe of an
     * expired timer are still written when it is asked for everything: what the silence of a full socket rests on.
     */
    @Test
    fun whatOnePathOwesIsWrittenAndTheOthersStaysOwed() =
        recordedTest {
            val pair = open(CongestionControl.Cubic())
            try {
                assertEquals(emptyList(), pair.sendsFrom(1), "no such path")
                pair.ping(pair.client)
                assertEquals(1, pair.sends(pair.client).size, "precondition: a ping is under way, and lost")
                pair.bringTimerForward(pair.client)
                assertIs<ProbeOutcome.Probed>(pair.probe(1))

                val beside = pair.sendsFrom(1)
                assertTrue(beside.isNotEmpty(), "the new path's probe was not written")
                assertEquals(setOf(1), beside.map { it.clientEndpoint }.toSet(), "what was asked for one path left from another")
                val rest = pair.sends(pair.client)
                assertTrue(rest.any { it.clientEndpoint == 0 }, "the probe of the expired timer was lost with the ask for another path")
            } finally {
                pair.close()
            }
        }

    /** A confirmed pair that holds spare ids, so that the client can probe its endpoint 1. */
    private suspend fun open(cc: CongestionControl): QuichePairByHand {
        val pair = QuichePairByHand.open(env, migrationSimOptions().withCongestionControl(cc))
        pair.exchange(DEFAULT_PATH_LATENCY) { true }
        pair.issueSpareCids(pair.server)
        pair.issueSpareCids(pair.client)
        pair.exchange(DEFAULT_PATH_LATENCY) { true }
        pair.pathEvents(pair.client)
        return pair
    }

    private companion object {
        const val REPLY_BYTES = 60_000
        const val SEVERAL_PACKETS = 10_000
    }
}

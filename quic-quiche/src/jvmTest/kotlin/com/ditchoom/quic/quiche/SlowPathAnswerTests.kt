package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A path whose answers are slow while acknowledgements of the questions come back fast, over the path that carries: the
 * question is repeated, and the answer to any of them proves the path (RFC 9000 section 8.2.3), no later than if nothing had
 * been repeated. The path is given up no sooner than three probe timeouts of a path nothing is known about (section 8.2.4).
 * A real quiche pair on virtual time.
 */
class SlowPathAnswerTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun theClientTakesTheFirstAnswerHoweverSlow() =
        recordedTest {
            for (slow in SLOW) {
                val took = probed { toServer, at -> if (at == PROBED && !toServer) slow else ONE_WAY }.validatedAt(Side.Client)
                assertTrue(took <= ONE_WAY + slow, "answers $slow slow: the client's path validated after $took")
            }
        }

    @Test
    fun theServerTakesTheFirstAnswerHoweverSlow() =
        recordedTest {
            for (slow in SLOW) {
                val took = probed { toServer, at -> if (at == PROBED && toServer) slow else ONE_WAY }.validatedAt(Side.Server)
                // The client's probe takes as long as its answer: the server learns of the path by it.
                assertTrue(took <= slow + ONE_WAY + slow, "answers $slow slow: the server's path validated after $took")
            }
        }

    @Test
    fun aServerWhoseClientMovedToASlowUplinkTakesTheFirstAnswer() =
        recordedTest {
            for (slow in SLOW) {
                val run = probed(everyMs = SPARSE) { toServer, at -> if (at == PROBED && toServer) slow else ONE_WAY }
                assertIs<MigrateOutcome.Migrated>(run.pair.migrate(PROBED))
                val took = run.validatedAt(Side.Server)
                assertTrue(took <= slow + ONE_WAY + slow, "answers $slow slow: the server's path validated after $took")
            }
        }

    /** The first answer is on its way until the client has asked three times; the others are lost. */
    @Test
    fun aLateAnswerToTheFirstOfThreeQuestionsProvesThePath() =
        recordedTest {
            val run = probed { _, _ -> ONE_WAY }
            val held = ArrayList<QuichePairByHand.Datagram>()
            run.toClient = { d ->
                if (d.clientEndpoint == PROBED) held += d
                d.clientEndpoint != PROBED
            }
            while (run.asked < 3) run.step()
            assertEquals(emptyList(), run.pair.pathEvents(run.pair.client))
            run.pair.deliver(held.take(1), run.pair.client)
            val events = run.pair.pathEvents(run.pair.client)
            run.pair.close()
            assertTrue(events.any { "Validated" in it }, "the answer to the first question was dropped: $events")
        }

    /** No answer at all, every question acknowledged: given up, by neither end before [LEAST_WAIT], after a few questions. */
    @Test
    fun aPathWithoutAnswersIsGivenUpNoSoonerThanAnUnknownPathNeeds() =
        recordedTest {
            val run = probed { _, _ -> ONE_WAY }
            run.toClient = { it.clientEndpoint != PROBED }
            val start = run.pair.elapsed
            val events = ArrayList<String>()
            while (events.isEmpty() && run.pair.elapsed - start < RUN) {
                run.step()
                events += run.pair.pathEvents(run.pair.client)
            }
            val took = run.pair.elapsed - start
            run.pair.close()
            assertTrue(events.any { "FailedValidation" in it }, "after $took: $events")
            assertTrue(took in LEAST_WAIT..MOST_WAIT, "given up after $took")
            assertTrue(run.asked <= MOST_QUESTIONS, "asked ${run.asked} times in $took")
        }

    private enum class Side { Client, Server }

    /** A pair with a path probed beside the one that carries traffic both ways; [delay] is each datagram's way, by direction and path. */
    private suspend fun probed(
        everyMs: Long = MESSAGE_EVERY,
        delay: (toServer: Boolean, endpoint: Int) -> Duration,
    ): Run {
        val pair = QuichePairByHand.open(env)
        pair.handshakeUpToTheClientsFinished(ONE_WAY)
        pair.exchange(ONE_WAY) { true }
        pair.issueSpareCids(pair.server)
        pair.issueSpareCids(pair.client)
        pair.exchange(ONE_WAY) { true }
        assertIs<ProbeOutcome.Probed>(pair.probe(PROBED))
        return Run(pair, everyMs, delay)
    }

    private class Run(
        val pair: QuichePairByHand,
        private val everyMs: Long,
        private val delay: (toServer: Boolean, endpoint: Int) -> Duration,
    ) {
        /** What the way to the client lets through. */
        var toClient: (QuichePairByHand.Datagram) -> Boolean = { true }

        /** Full datagrams the client sent on the probed path: its questions. */
        var asked = 0
            private set
        private val underway = ArrayList<Triple<Duration, Boolean, QuichePairByHand.Datagram>>()
        private var sent = 0

        fun step() {
            if (pair.elapsed.inWholeMilliseconds % everyMs == 0L) {
                pair.streamSend(pair.client, QuicStreamId(4L * sent), "x".repeat(MESSAGE), fin = true)
                pair.streamSend(pair.server, QuicStreamId(3L + 4L * sent), "y".repeat(MESSAGE), fin = true)
                sent++
            }
            for (d in pair.sends(pair.client)) {
                if (d.clientEndpoint == PROBED && d.bytes.size >= FULL) asked++
                underway += Triple(pair.elapsed + delay(true, d.clientEndpoint), true, d)
            }
            for (d in pair.sends(pair.server)) underway += Triple(pair.elapsed + delay(false, d.clientEndpoint), false, d)
            pair.elapse(STEP)
            val (due, later) = underway.partition { it.first <= pair.elapsed }
            underway.clear()
            underway += later
            for ((_, toServer, d) in due) {
                if (toServer) {
                    pair.deliver(listOf(d), pair.server)
                } else if (toClient(d)) {
                    pair.deliver(listOf(d), pair.client)
                }
            }
        }

        /** Runs until [side] has validated the probed path; how long that took from now. Closes the pair. */
        fun validatedAt(side: Side): Duration {
            val conn = if (side == Side.Client) pair.client else pair.server
            val start = pair.elapsed
            try {
                while (pair.elapsed - start < RUN) {
                    step()
                    val events = pair.pathEvents(conn)
                    assertTrue(events.none { "FailedValidation" in it }, "$side gave the path up after ${pair.elapsed - start}: $events")
                    if (events.any { "Validated" in it }) return pair.elapsed - start
                }
                error("$side never validated the path: ${pair.pathTable(conn)}")
            } finally {
                pair.close()
            }
        }
    }

    private companion object {
        const val PROBED = 1
        const val FULL = 1200
        const val MESSAGE = 40
        const val MESSAGE_EVERY = 50L

        /** Few enough that a new path's first window holds what goes out in two slow ways, and the answer besides. */
        const val SPARSE = 500L
        const val MOST_QUESTIONS = 5
        val SLOW = listOf(200, 400, 700, 1000, 1500, 2500).map { it.milliseconds }
        val ONE_WAY = 30.milliseconds
        val STEP = 10.milliseconds
        val RUN = 40.seconds

        /** Three probe timeouts of kInitialRtt and a 25 ms acknowledgement delay, 1,024 ms each (RFC 9002 section 6.2). */
        val LEAST_WAIT = 3_072.milliseconds
        val MOST_WAIT = 5.seconds
    }
}

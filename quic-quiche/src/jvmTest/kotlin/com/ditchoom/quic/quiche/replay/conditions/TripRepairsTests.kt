package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.quic.quiche.replay.conditions.TripScripts.OpeningPace
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the two repairs (a full socket no longer holds back the others; a late acknowledgement no longer ends the search for a path) are held to over
 * the longest recorded silence, with the openings the phone's other connections had. The bounds are the measurements with room for the script's
 * uncertainty (see [TripReplayTests]): the recording is the phone's side only, a datagram sent into a span without an answer is lost or held (both
 * are run), and a socket opened beside the carrying one getting through when another connection did is an assumption. Not the recorded figures: the
 * script cannot make the peer's side, so the idle timeout is [LIVED] (see [TripReplayTests]).
 */
class TripRepairsTests {
    private fun run(
        lane: String,
        outage: OutageIs,
    ): Pair<Replayed, Duration> {
        val trip = TripScripts.all.first { it.name == "EP7" && it.lane == lane }
        val conditions = TripScripts.withOpenings(trip.conditions.copy(outage = outage, idleTimeout = LIVED), OpeningPace.Quick)
        return ConditionReplay(conditions).run() to TripScripts.moveAt(conditions)
    }

    /** The lane where the socket fills early: the first and the last opening are used, and the silence ends well before the recorded one. */
    @Test
    fun theOpeningsAreUsedWhenTheSocketIsFull() {
        val (replayed, move) = run("v6", OutageIs.Loss)
        val dark = TripMeasure.dark(replayed, move)
        println("[trip] EP7 v6 Loss dark=${dark.text()}")
        assertTrue(!dark.toTheEnd && dark.longest <= 70.seconds, "EP7 v6 dark ${dark.text()}; the recorded one is 134 s")
        val openings = replayed.conditions.openings
        for (n in listOf(0, 2)) {
            val opening = openings[n]
            assertTrue(
                replayed.clientArrivals.any {
                    it >= opening.from && it <= opening.until
                },
                "opening ${n + 1} unused: ${TripMeasure.use(replayed, opening, move)}",
            )
        }
    }

    @Test
    fun aHeldOutageEndsSoonerStill() {
        for (lane in listOf("v4", "v6")) {
            val (replayed, move) = run(lane, OutageIs.Held)
            val dark = TripMeasure.dark(replayed, move)
            println("[trip] EP7 $lane Held dark=${dark.text()}")
            assertTrue(
                !dark.toTheEnd &&
                    dark.longest <= 45.seconds,
                "EP7 $lane Held dark ${dark.text()}",
            )
        }
    }

    /** The lane whose socket is full before the new one's first question is due: the question leaves beside it, in the first opening. */
    @Test
    fun theQuestionLeavesBesideTheFullSocket() {
        val (replayed, move) = run("v4", OutageIs.Loss)
        val dark = TripMeasure.dark(replayed, move)
        println("[trip] EP7 v4 Loss dark=${dark.text()}")
        assertTrue(!dark.toTheEnd && dark.longest <= 70.seconds, "EP7 v4 dark ${dark.text()}")
    }

    /**
     * The longest silence as the server saw it: what the phone sent was held and let go in moments. The new socket's question is among what the third
     * lets go, and the answer, seconds late, finds the socket still open. The phone had closed it on an acknowledgement older than the question.
     */
    @Test
    fun aQuestionThatWasHeldIsAnsweredWhenItIsLetGo() {
        for (lane in listOf("v4", "v6")) {
            for (seed in 1L..SEEDS) {
                val trip = TripScripts.all.first { it.name == "EP7" && it.lane == lane }
                val base = trip.conditions.copy(outage = OutageIs.Held, idleTimeout = LIVED)
                val conditions = TripScripts.withOpenings(base, OpeningPace.Quick, TripScripts.serverSaw)
                val dark = TripMeasure.dark(ConditionReplay(conditions, seed = seed).run(), TripScripts.moveAt(conditions))
                println("[trip] EP7 $lane as the server saw it, seed $seed, dark=${dark.text()}")
                assertTrue(!dark.toTheEnd && dark.longest <= FIFTH_OPENING, "EP7 $lane seed $seed dark ${dark.text()}")
            }
        }
    }

    private companion object {
        const val SEEDS = 7L

        /** The fifth of [TripScripts.serverSaw] ends 52.4 s after the move; the silence begins no more than a few seconds before it. */
        val FIFTH_OPENING = 55.seconds

        val LIVED = 600.seconds
    }
}

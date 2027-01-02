package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.quic.quiche.replay.conditions.TripScripts.OpeningPace
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The trips of [TripReplayTests] over [SEEDS] seeds each: one seed's silence says little, as whether an answer crosses a window of a second or two
 * before it shuts is the draw of one delay, and a datagram more or less shifts every draw after it. Prints one `SEEDS` line per trip and variant:
 * the silence's middle, mean and longest, and what was sent in a minute of it, and how many sockets were opened.
 */
class TripSeedsTests {
    @Test
    fun theTripsOverManySeeds() {
        for (outage in OutageIs.entries) {
            for (trip in TripScripts.all) {
                val base = trip.conditions.copy(outage = outage, idleTimeout = LIVED)
                val conditions = if (trip.name == "EP7") TripScripts.withOpenings(base, OpeningPace.Quick) else base
                val move = TripScripts.moveAt(conditions)
                val runs = (1L..SEEDS).map { ConditionReplay(conditions, seed = it).run() }
                val darks = runs.map { TripMeasure.dark(it, move).longest }.sorted()
                val mean = darks.fold(Duration.ZERO) { a, b -> a + b } / darks.size
                println(
                    "SEEDS ${trip.name} ${trip.lane} ${outage.name} median=${darks[darks.size / 2].text()} mean=${mean.text()} " +
                        "most=${darks.last().text()} sentPerMinute=${"%.0f".format(runs.map { perMinute(it, move) }.average())} " +
                        "bytesPerMinute=${"%.0f".format(runs.map { bytesPerMinute(it, move) }.average())} " +
                        "opened=${"%.1f".format(runs.map { it.opened.size }.average())}",
                )
                assertTrue(
                    darks[darks.size / 2] <= MIDDLE,
                    "${trip.name} ${trip.lane} $outage: the silence's middle ${darks[darks.size / 2].text()}",
                )
            }
        }
    }

    private fun silence(
        replayed: Replayed,
        move: Duration,
    ): Pair<Duration, Duration> {
        val end = (replayed.outcome as? Outcome.Ended)?.at ?: replayed.conditions.runFor
        val answers = replayed.echoes.map { it.answeredAt } + end
        return answers.zipWithNext().filter { it.second > move }.maxBy { it.second - it.first }
    }

    private fun minutes(silence: Pair<Duration, Duration>) = (silence.second - silence.first) / 60.seconds

    private fun perMinute(
        replayed: Replayed,
        move: Duration,
    ): Double = silence(replayed, move).let { s -> replayed.clientSends.count { it > s.first && it < s.second } / minutes(s) }

    private fun bytesPerMinute(
        replayed: Replayed,
        move: Duration,
    ): Double =
        silence(replayed, move).let { s ->
            replayed.clientSends.indices
                .filter { replayed.clientSends[it] > s.first && replayed.clientSends[it] < s.second }
                .sumOf { replayed.clientSizes[it] } / minutes(s)
        }

    private companion object {
        const val SEEDS = 21L

        /** The longest middle is EP1's, 64 s, whose script has next to no opening before that. */
        val MIDDLE = 70.seconds
        val LIVED = 600.seconds
    }
}

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.SeededQuicheApi
import com.ditchoom.quic.quiche.jvmSimRandomPin
import com.ditchoom.quic.quiche.sim.QuicheEntropy
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Searches [SeededMoves] for a connection that ended or an id that stayed away, over as many seeds as asked for, quiche's own draws
 * seeded too, so that a seed it names plays the same again:
 *
 * ```
 * MOVES_SEARCH=<first seed>,<seeds>,<loss> ./gradlew :quic-quiche:jvmSimTest --tests '*MovesLossSearchTests' --rerun
 * ```
 *
 * A run takes about 0.2 s, and MovesGiveIdsBackVirtualTests makes 24 of them on every gate: this is for a change of what a path or an id
 * goes through, and skipped without the variable. 9,006 seeds at 0.12 and 9,006 at 0.05 were the last ones made.
 */
class MovesLossSearchTests {
    @Test
    fun everySeedEndsWithTheConnectionAndItsIds() {
        val asked = System.getenv("MOVES_SEARCH").orEmpty()
        assumeTrue("MOVES_SEARCH names no seeds", asked.isNotEmpty())
        val (first, seeds, loss) = asked.split(",")
        val wrong = ArrayList<String>()
        for (seed in first.toLong() until first.toLong() + seeds.toLong()) {
            val pin = jvmSimRandomPin()
            val moves =
                SeededMoves(
                    loss.toDouble(),
                    clientApi = { SeededQuicheApi(it, { QuicheEntropy.Seeded(seed, pin) }, QuicRole.Client) },
                    serverApi = { SeededQuicheApi(it, { QuicheEntropy.Seeded(seed, pin) }, QuicRole.Server) },
                )
            when (val outcome = moves.run(seed)) {
                is SeededMoves.Outcome.Whole -> Unit
                is SeededMoves.Outcome.IdsMissing, is SeededMoves.Outcome.Ended -> {
                    println("MOVES seed $seed: $outcome")
                    wrong += "seed $seed: $outcome"
                }
            }
        }
        println("MOVES $seeds seeds from $first at $loss: ${wrong.size} wrong")
        assertEquals(emptyList(), wrong)
    }
}

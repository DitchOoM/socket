package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.testkit.search.SearchBreadth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * However a connection moved, landed or not, on a link that delays, reorders and loses: once all is quiet each end holds as many
 * spare ids of its peer's as at the start. An id that stays with a path nobody uses is gone for good, and an end without one
 * cannot leave a dead path.
 */
class MovesGiveIdsBackVirtualTests {
    @Test
    fun onceAllIsQuietBothEndsHoldTheIdsTheyStartedWith() {
        val moves = SeededMoves(LOSS)
        var made = 0
        val wrong = ArrayList<String>()
        for (seed in SEEDS.seeds) {
            when (val outcome = moves.run(seed)) {
                is SeededMoves.Outcome.Whole -> made += outcome.moves
                is SeededMoves.Outcome.IdsMissing, is SeededMoves.Outcome.Ended -> wrong += "seed $seed: $outcome"
            }
        }
        assertEquals(emptyList(), wrong)
        assertTrue(made > SEEDS.count * SeededMoves.EPISODES / 2, "only $made moves were asked for")
    }

    private companion object {
        /** The loss, delay and move draws of 24 seeds on the desktop; a slow host runs the first 2 of them (a seeded search of common code). */
        val SEEDS = SearchBreadth.of(onDesktop = 24, onSlowHost = 2)
        const val LOSS = 0.05
    }
}

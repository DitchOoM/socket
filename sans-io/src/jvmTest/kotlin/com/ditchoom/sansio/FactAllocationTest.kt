@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * With no observer a fact costs nothing: telling a [Watch.Off] builds and allocates 0 B (the smallest of the measured
 * rounds, so a JIT compile request's one-off charge does not count). With an observer the cost of telling one is the fact
 * itself, then its text is made only when the observer asks for it; both are printed per event for the cost table.
 */
class FactAllocationTest {
    private val at = Where.Session("session#3")
    private val off: Watch = Watch.Off
    private val sink = Observer { }
    private val on: Watch = Watch.of(sink, { lane -> lane.drain() })
    private val state = SessionState.Connecting(2)
    private val ended = SessionState.Closed(End.WeFinished)

    @Test
    fun anOffWatchTellsAFactForNothing() = assertEquals(0L, perEvent { off.tell { SessionChanged(state, at) } })

    @Test
    fun anOnWatchCostsTheFactAndTheTextOnlyWhenAsked() {
        val told = perEvent { on.tell { SessionChanged(state, at) } }
        val fact = SessionChanged(state, at)
        val closing = SessionChanged(ended, at)
        val text = perEvent { fact.toString() }
        val textClosed = perEvent { closing.toString() }
        val oldText = perEvent { "${fact.level} ${fact.at} SessionChanged($state)" }
        println("FACT-COST tell $told B, toString $text B (closed $textClosed B), old-style template $oldText B")
    }

    private inline fun perEvent(crossinline body: () -> Any): Long {
        repeat(WARM_UP) { repeat(PER_ROUND) { body() } }
        return AllocationWindows.smallestOf { repeat(PER_ROUND) { body() } } / PER_ROUND
    }

    private companion object {
        const val WARM_UP = 200
        const val PER_ROUND = 5_000
    }
}

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.path.PathNews
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A client whose process is stopped for ten seconds with an echo lost, on a real core pair on virtual time: it asks its path before it leaves it. */
class StoppedClientVirtualTests {
    @Test
    fun aClientThatWasStoppedKeepsAPathThatAnswers() =
        standbyRun(attached = false) { run ->
            run.pair.runFor(5.seconds)
            val before = run.carried.ticket
            run.pair.defaultDark = true
            run.pair.runFor(300.milliseconds)
            run.pair.defaultDark = false
            run.pair.stall(10.seconds)
            run.pair.runFor(5.seconds)
            assertEquals(0, run.unpinned, "a fresh port for a path nobody had asked")
            assertEquals(before, run.carried.ticket)
            assertIs<PathNews.Answering>(
                run.pair.client.parts.news
                    .read(),
            )
        }

    /** The network went meanwhile: the path is asked, does not answer, and is left. */
    @Test
    fun aClientThatWasStoppedStillLeavesAPathThatIsDead() =
        standbyRun { run ->
            run.pair.runFor(5.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(300.milliseconds)
            run.pair.stall(10.seconds)
            run.pair.runFor(5.seconds)
            assertEquals(STANDBY_CELLULAR, run.carried.network)
        }
}

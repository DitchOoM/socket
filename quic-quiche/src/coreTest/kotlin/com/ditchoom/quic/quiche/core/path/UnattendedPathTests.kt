package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.activePathProbesOf
import com.ditchoom.quic.quiche.core.testing.AS_MEANT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A client whose process is stopped with an answer owed: the time nobody was here says nothing of its path, which is asked before it is judged. */
class UnattendedPathTests {
    private class Facts : PathFacts by ClientMachineTests.Rig() {
        var expiries = 0L

        override fun activeProbes() = ActiveProbes(activePathProbesOf(0L, expiries))

        override fun activeRttNanos() = 60 * MS
    }

    private val facts = Facts()
    private val silence = PathSilence(facts, SilenceRule(Silence.On, Span(30 * SECOND), PathNewsCell(), AS_MEANT)).also { it.baseline() }

    private fun serve(
        at: Long,
        data: Long = 1L,
    ): ProbeStep {
        val now = Nanos(at)
        silence.handed(now, data, pings = 0L)
        silence.verdict(now)
        return silence.probe(now, readers = 0, handedUp = 0L)
    }

    private fun expired(at: Long) {
        facts.expiries++
        silence.sample(Nanos(at))
    }

    /** One write without an answer and ten seconds without a process: the path is asked at once, by a client that reads nothing too, and not left. */
    @Test
    fun aPathIsAskedAfterTheStopAndNotLeft() {
        serve(SECOND)
        silence.unattended()
        assertEquals(ProbeStep.Pinged, serve(11 * SECOND))
        assertIs<PathNews.Answering>(silence.now())
        assertEquals(ProbeStep.Rested, serve(11 * SECOND + MS), "asked once")
        silence.answered(Nanos(11 * SECOND + 60 * MS))
        assertEquals(ProbeStep.Rested, serve(20 * SECOND))
        assertIs<PathNews.Answering>(silence.now())
    }

    /** Four questions before the stop and quiche's fifth right after it: four were enough before, and count no more. */
    @Test
    fun theQuestionsBeforeTheStopCountNoMore() {
        serve(SECOND)
        for (at in listOf(200, 600, 1_400)) expired(SECOND + at * MS)
        silence.unattended()
        expired(11 * SECOND)
        assertEquals(ProbeStep.Pinged, serve(11 * SECOND))
        assertIs<PathNews.Answering>(silence.now())
    }

    /** What nobody answers after the stop either is late and then silent, as at any time. */
    @Test
    fun aPathThatDoesNotAnswerAfterTheStopIsSilentInItsUsualTime() {
        serve(SECOND)
        silence.unattended()
        serve(11 * SECOND)
        serve(11 * SECOND + 700 * MS)
        assertIs<PathNews.Late>(silence.now())
        serve(15 * SECOND - MS)
        assertIs<PathNews.Late>(silence.now())
        serve(15 * SECOND)
        assertIs<PathNews.Silent>(silence.now())
    }

    /** A path called silent before the stop has not answered since: it stays silent until it does. */
    @Test
    fun aPathSilentBeforeTheStopStaysSilent() {
        serve(SECOND)
        serve(5 * SECOND)
        silence.unattended()
        assertIs<PathNews.Silent>(silence.now())
    }

    private companion object {
        const val MS = 1_000_000L
        const val SECOND = 1_000 * MS
    }
}

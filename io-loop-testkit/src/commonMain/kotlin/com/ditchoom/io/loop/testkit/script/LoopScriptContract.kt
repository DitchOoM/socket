package com.ditchoom.io.loop.testkit.script

import com.ditchoom.io.loop.testkit.JupiterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * What a loop costs and whom it lets wait, in exact numbers over a [ScriptedSystem]. [today] is what the loop does now: a number may go down, and
 * is then written down here, and never up. The numbers are no times, so no machine changes them.
 */
@OptIn(ExperimentalMultiplatform::class)
abstract class LoopScriptContract {
    protected abstract fun loop(): ScriptedLoop

    protected abstract val today: LoopNumbers

    /** More calls than one turn of the loop takes for a flood it only takes, and for one it answers. */
    protected open val longestTurn: Int = 40
    protected open val longestAnsweringTurn: Int = 40

    private val scenarios = LoopScenarios { loop() }

    private fun holds(
        what: String,
        now: Any,
        was: Any,
    ) = assertEquals(was, now, "$what: fewer is better and is written down, more is not taken")

    @Test
    @JupiterTest
    fun aMessageAndItsAnswerCostWhatTheyDid() = holds("an echo of 64 bytes", scenarios.echo(), today.echo)

    @Test
    @JupiterTest
    fun aThousandIdleConnectionsCostAnEchoNothing() = holds("an echo beside 1,000 idle ones", scenarios.echo(idle = 1_000), today.echo)

    @Test
    @JupiterTest
    fun aThousandIdleConnectionsAskNothingOfTheSystem() = assertEquals(Calls(), scenarios.idle(1_000))

    @Test
    @JupiterTest
    fun aTimerSetAgainAtEachMessageCostsWhatItDid() = holds("an echo that sets a timer", scenarios.echoWithTimer(), today.echoWithTimer)

    @Test
    @JupiterTest
    fun aBurstCostsWhatItDid() = holds("32 messages at once", scenarios.burst(), today.burst)

    @Test
    @JupiterTest
    fun aWakeForNothingCostsWhatItDid() = holds("a wake for nothing", scenarios.spurious(), today.spurious)

    @Test
    @JupiterTest
    fun workForASleepingLoopCostsWhatItDid() = holds("work handed over", scenarios.post(), today.post)

    /** Work handed over together wakes the loop once. */
    @Test
    @JupiterTest
    fun tenWorksAtOnceCostWhatOneCosts() = holds("ten works handed over at once", scenarios.post(works = 10), today.post)

    @Test
    @JupiterTest
    fun aFloodLetsAQuietConnectionWaitNoLongerThanItDid() =
        letsWait("beside a flood", scenarios.besideAFlood(1, longestTurn), today.besideAFlood)

    /** How many are quiet changes nothing for the one that has news. */
    @Test
    @JupiterTest
    fun norAmongTen() = letsWait("beside a flood, among 10", scenarios.besideAFlood(10, longestTurn), today.besideAFlood)

    @Test
    @JupiterTest
    fun norAmongAThousand() = letsWait("beside a flood, among 1,000", scenarios.besideAFlood(1_000, longestTurn), today.besideAFlood)

    @Test
    @JupiterTest
    fun aFloodThatIsAnsweredLetsAQuietConnectionWaitNoLongerThanItDid() =
        letsWait(
            "beside a flood that is answered",
            scenarios.besideAFlood(1, longestAnsweringTurn, Conduct.Answers),
            today.besideAnAnsweredFlood,
        )

    @Test
    @JupiterTest
    fun endlessWorkLetsAConnectionWaitNoLongerThanItDid() =
        letsWait("beside endless work", scenarios.besideEndlessWork(), today.besideEndlessWork)

    @Test
    @JupiterTest
    fun aFloodLetsATimerWaitNoLongerThanItDid() =
        letsWait("a timer beside a flood", scenarios.timerBesideAFlood(longestTurn), today.timerBesideAFlood)

    @Test
    @JupiterTest
    fun noNewsIsLostWhereverItFalls() = assertEquals(emptyList(), scenarios.lostNews())

    private fun letsWait(
        what: String,
        now: Waited,
        was: Others,
    ) = holds(what, assertIs<Waited.Served>(now, what).others, was)
}

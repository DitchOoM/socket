package com.ditchoom.tcp.nio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

class EndingStepsTest {
    @Test
    fun eachStepIsTakenOnceAndNeitherTakesTheOther() {
        val steps = EndingSteps()
        val answers = listOf(steps.endChannel(), steps.decideGoodbye(), steps.endChannel(), steps.decideGoodbye())
        assertEquals(listOf(true, true, false, false), answers)
    }

    /** The close runs inside the call that tells it the goodbye is over, the earliest a close on another thread can. */
    @Test
    fun aCloseThatWaitsForTheGoodbyeOfAResetEndsNothingAheadOfIt() {
        val steps = EndingSteps()
        val goodbyeOver = CompletableDeferred<Unit>()
        val order = ArrayList<String>()
        CoroutineScope(Dispatchers.Unconfined).launch {
            goodbyeOver.await()
            order += "close"
        }
        steps.resetting(goodbyeOver, givesUp = { steps.decideGoodbye() }) { order += "reset" }
        assertEquals(listOf("reset", "close"), order)
    }

    /** A reset beside a goodbye that a close is saying: that close alone says when it is over. */
    @Test
    fun aResetBesideAGoodbyeUnderWayDoesNotSayThatItIsOver() {
        val steps = EndingSteps()
        val goodbyeOver = CompletableDeferred<Unit>()
        steps.decideGoodbye()
        steps.resetting(goodbyeOver, givesUp = { steps.decideGoodbye() }) { }
        assertEquals(false, goodbyeOver.isCompleted)
    }
}

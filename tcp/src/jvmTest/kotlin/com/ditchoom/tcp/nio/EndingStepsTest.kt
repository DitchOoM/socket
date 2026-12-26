package com.ditchoom.tcp.nio

import kotlin.test.Test
import kotlin.test.assertEquals

class EndingStepsTest {
    @Test
    fun eachStepIsTakenOnceAndNeitherTakesTheOther() {
        val steps = EndingSteps()
        val answers = listOf(steps.endChannel(), steps.decideGoodbye(), steps.endChannel(), steps.decideGoodbye())
        assertEquals(listOf(true, true, false, false), answers)
    }
}

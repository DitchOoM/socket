package com.ditchoom.transport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** [SlowStep.Over.of]: a bound above zero is made, any other is refused with what was given. */
class SlowStepMadeTests {
    @Test
    fun aBoundIsPositive() {
        assertEquals(1.nanoseconds, assertIs<SlowStep.Over.Made.Ok>(SlowStep.Over.of(1.nanoseconds)).slowStep.bound)
        for (given in listOf(Duration.ZERO, (-1).seconds)) {
            assertEquals(given, assertIs<SlowStep.Over.Made.NotPositive>(SlowStep.Over.of(given)).given)
        }
    }
}

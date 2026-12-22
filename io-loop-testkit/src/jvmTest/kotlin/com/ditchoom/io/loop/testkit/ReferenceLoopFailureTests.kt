package com.ditchoom.io.loop.testkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** What the suite's work throws on a reference loop is the suite's failure: the loop says it where the suite stops it, and prints nothing. */
class ReferenceLoopFailureTests {
    @Test
    fun workThatThrowsIsThrownByStop() {
        val loop = ReferenceLoop(SpinPoller()).started()
        val boom = IllegalArgumentException("the suite's work failed")
        loop.work({ throw boom }, {}).hand()
        val failure = assertFailsWith<IllegalStateException> { loop.stop() }
        assertSame(boom, failure.cause)
        assertEquals("the reference loop stopped by its work", failure.message)
    }
}

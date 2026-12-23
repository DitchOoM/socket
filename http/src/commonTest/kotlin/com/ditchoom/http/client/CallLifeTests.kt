package com.ditchoom.http.client

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The end of a call is told once, and one of the call and its run gives the exchange back. */
class CallLifeTests {
    private val life = CallLife().also { assertTrue(it.claim()) }

    @Test
    fun aCallEndsOnce() {
        assertTrue(life.endCall())
        assertFalse(life.endCall(), "a second end has nothing to give back")
        assertTrue(life.isOver, "it may be pooled")
        assertFalse(life.beginRun(), "a call that is over begins no run")
        life.free()
        assertFalse(life.endCall(), "a pooled exchange is nobody's to end")
        assertTrue(life.claim())
    }

    @Test
    fun aCallThatEndsDuringItsRunLeavesTheExchangeToTheRun() {
        assertTrue(life.beginRun())
        assertFalse(life.endCall())
        assertFalse(life.endCall())
        assertTrue(life.endRun())
        assertFalse(life.isOver, "a run that outlived its call: never pooled again")
        assertFalse(life.endCall())
    }

    @Test
    fun anAttemptThatWasLeftKeepsTheExchangeOutOfThePool() {
        assertTrue(life.beginRun())
        life.leave()
        assertFalse(life.endRun())
        assertTrue(life.endCall())
        assertFalse(life.isOver)
    }
}

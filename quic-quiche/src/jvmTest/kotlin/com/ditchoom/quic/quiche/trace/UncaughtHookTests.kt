package com.ditchoom.quic.quiche.trace

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** [UncaughtHook] in the process's one place for such a handler: set once, for good, so it can never take another library's away. */
class UncaughtHookTests {
    private val own = Thread.getDefaultUncaughtExceptionHandler()
    private val calls = ArrayList<String>()

    @AfterTest
    fun restore() = Thread.setDefaultUncaughtExceptionHandler(own)

    private fun crash() = Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException())

    @Test
    fun theHandlerThatWasThereIsCalledAfter() {
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> calls += "app" }
        UncaughtHook { calls += "hand on" }.set()
        crash()
        assertEquals(listOf("hand on", "app"), calls)
    }

    @Test
    fun aHandlerSetLaterStaysAndCallsItUnderneath() {
        UncaughtHook { calls += "hand on" }.set()
        val under = Thread.getDefaultUncaughtExceptionHandler()!!
        val later =
            Thread.UncaughtExceptionHandler { thread, failure ->
                calls += "later"
                under.uncaughtException(thread, failure)
            }
        Thread.setDefaultUncaughtExceptionHandler(later)
        assertSame(later, Thread.getDefaultUncaughtExceptionHandler())
        crash()
        assertEquals(listOf("later", "hand on"), calls)
    }
}

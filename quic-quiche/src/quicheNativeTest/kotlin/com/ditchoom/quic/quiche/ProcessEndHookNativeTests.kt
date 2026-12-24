@file:OptIn(ExperimentalNativeApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.quiche.trace.ProcessEndHook
import kotlin.experimental.ExperimentalNativeApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** [ProcessEndHook] in the process's one place for such a hook: set once, for good, over the one it took the place of. */
class ProcessEndHookNativeTests {
    private val own = getUnhandledExceptionHook()

    @AfterTest
    fun restore() {
        setUnhandledExceptionHook(own)
    }

    @Test
    fun theHookThatWasThereIsCalledAfter() {
        val calls = ArrayList<String>()
        setUnhandledExceptionHook { calls += "app" }
        ProcessEndHook { calls += "hand on" }.set()
        processUnhandledException(IllegalStateException())
        assertEquals(listOf("hand on", "app"), calls)
    }
}

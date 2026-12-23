package com.ditchoom.io

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** `Dispatchers.Main` in a process that has no main dispatcher. */
class StartOwedWithoutAMainThreadTest {
    @Test
    fun theEndIsSaidAndTheJobIsOver() =
        runBlocking {
            val parent = SupervisorJob()
            val said = ArrayList<WorkEnd>()
            CoroutineScope(parent + Dispatchers.Main).startOwed(begins = Begins.WhileActive, work = { }) { said += it }.join()
            assertEquals(listOf<WorkEnd>(WorkEnd.NeverRan), said)
            assertEquals(0, parent.children.count())
        }
}

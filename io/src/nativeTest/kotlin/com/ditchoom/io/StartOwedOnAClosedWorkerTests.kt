package com.ditchoom.io

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The native twin of the JVM's `StartOwedOnAGoneDispatcherTest`: here a closed worker refuses the start itself. */
class StartOwedOnAClosedWorkerTests {
    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    @Test
    fun theEndIsSaidAndTheJobIsOver() =
        runTest {
            val gone = newSingleThreadContext("gone").also { it.close() }
            val parent = SupervisorJob()
            val said = ArrayList<WorkEnd>()
            CoroutineScope(parent + gone).startOwed(begins = Begins.WhileActive, work = { }) { said += it }.join()
            assertEquals(listOf<WorkEnd>(WorkEnd.NeverRan), said)
            assertEquals(0, parent.children.count())
        }
}

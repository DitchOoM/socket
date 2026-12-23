package com.ditchoom.io

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Work started after its dispatcher's threads are gone, its scope still active: kotlinx cancels it and runs it elsewhere, and its end is said. */
class StartOwedOnAGoneDispatcherTest {
    @Test
    fun workWhoseThreadsAreGoneSaysNeverRan() =
        runBlocking {
            val gone = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            gone.close()
            val said = ArrayList<WorkEnd>()
            CoroutineScope(SupervisorJob() + gone).startOwed(begins = Begins.WhileActive, work = { }) { said += it }.join()
            assertEquals(listOf<WorkEnd>(WorkEnd.NeverRan), said)
        }

    /**
     * A `limitedParallelism` view hands its worker to the executor, which refuses it: kotlinx runs that worker on `Dispatchers.IO`, and the
     * refusal does not cancel the job of the work (the worker's context has none). So the work of a view of a closed executor does run, there:
     * [WorkEnd.NeverRan] is said for a dispatcher that refuses the work itself, not for one behind a view.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun workBehindAViewOfAGoneExecutorRunsOnTheIoPoolAndIsNotNeverRan() =
        runBlocking {
            val gone = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            gone.close()
            val said = ArrayList<WorkEnd>()
            var ranOn = ""
            CoroutineScope(SupervisorJob() + gone.limitedParallelism(1))
                .startOwed(begins = Begins.WhileActive, work = { ranOn = Thread.currentThread().name }) { said += it }
                .join()
            assertEquals(listOf<WorkEnd>(WorkEnd.Returned), said)
            assertTrue(ranOn.startsWith("DefaultDispatcher-worker"), ranOn)
        }
}

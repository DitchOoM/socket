package com.ditchoom.socket.testkit.flight

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JobTreeTests {
    @Test
    fun everyNamedChildIsListedActiveBeneathItsParent() =
        recordedTest {
            launch(CoroutineName("reader")) { launch(CoroutineName("decoder")) { awaitCancellation() } }
            launch { awaitCancellation() }
            testScheduler.runCurrent()
            val lines = jobTreeOf(coroutineContext.job).text.lines().filter { it.isNotEmpty() }
            assertEquals(4, lines.size, "$lines")
            assertTrue(lines[0].startsWith("unnamed ") && lines[0].endsWith(" Active"), lines[0])
            assertTrue(lines.any { it.startsWith("  reader ") && it.endsWith(" Active") }, "$lines")
            assertTrue(lines.any { it.startsWith("    decoder ") && it.endsWith(" Active") }, "$lines")
            coroutineContext.job.cancelChildren()
        }

    @Test
    fun aCancelledChildReadsCancelledAndAFinishedOneCompleted() =
        recordedTest {
            val done = launch(CoroutineName("done")) { }
            val cancelled = launch(CoroutineName("cut")) { awaitCancellation() }
            done.join()
            cancelled.cancel()
            cancelled.join()
            assertEquals(JobState.Completed, stateOf(done))
            assertEquals(JobState.Cancelled, stateOf(cancelled))
        }

    @Test
    fun aTreeBeyondTheBoundIsCutWithACountOfTheRest() =
        recordedTest {
            repeat(MAX_JOBS + 5) { launch { awaitCancellation() } }
            val text = assertIs<JobsDump.Walked>(jobTreeOf(coroutineContext.job)).text
            assertEquals(MAX_JOBS + 1, text.lines().filter { it.isNotEmpty() }.size)
            assertTrue(text.endsWith("+6 more\n"), text.takeLast(30))
            coroutineContext.job.cancelChildren()
        }
}

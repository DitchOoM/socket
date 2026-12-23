package com.ditchoom.io

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Work begun with [startOwed] says exactly one end, whichever way it goes. The dispatcher is stepped by the test, so each order is forced. */
class StartOwedTests {
    /** Runs what was dispatched when told to. */
    private class Stepped : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = tasks.addLast(block)

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private val steps = Stepped()
    private val uncaught = ArrayList<Throwable>()
    private val parent = SupervisorJob()
    private val scope = CoroutineScope(parent + steps + CoroutineExceptionHandler { _, thrown -> uncaught += thrown })
    private val said = ArrayList<String>()
    private var ran = 0

    private fun note(how: WorkEnd) {
        said +=
            when (how) {
                WorkEnd.Returned -> "returned"
                WorkEnd.NeverRan -> "never ran"
                is WorkEnd.Cancelled -> "cancelled"
                is WorkEnd.Threw -> "threw ${how.thrown.message}"
            }
    }

    @Test
    fun aBodyThatReturnsSaysReturned() {
        val job = scope.startOwed(begins = Begins.WhileActive, work = { ran++ }, onEnd = ::note)
        assertEquals(emptyList(), said)
        steps.runAll()
        assertEquals(1, ran)
        assertEquals(listOf("returned"), said)
        assertFalse(job.isCancelled)
    }

    @Test
    fun aScopeCancelledBeforeTheStartSaysNeverRan() {
        scope.cancel()
        val job = scope.startOwed(begins = Begins.WhileActive, work = { ran++ }, onEnd = ::note)
        steps.runAll()
        assertEquals(0, ran)
        assertEquals(listOf("never ran"), said)
        assertTrue(job.isCompleted && job.isCancelled)
    }

    @Test
    fun aScopeThatCompletedInOrderSaysNeverRan() {
        assertTrue((parent as kotlinx.coroutines.CompletableJob).complete())
        val job = scope.startOwed(begins = Begins.WhileActive, work = { ran++ }, onEnd = ::note)
        steps.runAll()
        assertEquals(0, ran)
        assertEquals(listOf("never ran"), said)
        assertTrue(job.isCompleted)
    }

    @Test
    fun aJobCancelledBetweenTheStartAndItsFirstTurnSaysNeverRan() {
        val job = scope.startOwed(begins = Begins.WhileActive, work = { ran++ }, onEnd = ::note)
        job.cancel()
        assertEquals(emptyList(), said)
        steps.runAll()
        assertEquals(0, ran)
        assertEquals(listOf("never ran"), said)
    }

    @Test
    fun aBodyThatAlwaysBeginsRunsToItsFirstWaitInACancelledJob() {
        val job =
            scope.startOwed(begins = Begins.Always, work = {
                ran++
                yield()
                ran++
            }, onEnd = ::note)
        job.cancel()
        steps.runAll()
        assertEquals(1, ran)
        assertEquals(listOf("cancelled"), said)
    }

    @Test
    fun aBodyCancelledWhileItWaitsSaysCancelled_andItsJobEndsAfterThat() {
        var overWhenSaid = true
        lateinit var job: Job
        job =
            scope.startOwed(begins = Begins.WhileActive, work = {
                ran++
                awaitCancellation()
            }) {
                note(it)
                overWhenSaid = job.isCompleted
            }
        steps.runAll()
        assertEquals(1, ran)
        job.cancel()
        steps.runAll()
        assertEquals(listOf("cancelled"), said)
        assertFalse(overWhenSaid)
        assertTrue(job.isCompleted && job.isCancelled)
        assertEquals(emptyList(), uncaught)
    }

    @Test
    fun aThrowIsSaidAndReachesTheScopeAsItsOwnSelf() {
        val bug = IllegalStateException("bug")
        val job = scope.startOwed(begins = Begins.WhileActive, work = { throw bug }, onEnd = ::note)
        steps.runAll()
        assertEquals(listOf("threw bug"), said)
        assertSame(bug, uncaught.single())
        assertTrue(job.isCancelled)
    }

    @Test
    fun aThrowEndsAScopeWhoseChildrenFailTogether() {
        val together = Job()
        val all = CoroutineScope(together + steps + CoroutineExceptionHandler { _, thrown -> uncaught += thrown })
        all.startOwed(begins = Begins.WhileActive, work = { throw IllegalStateException("bug") }, onEnd = ::note)
        val other = all.startOwed(begins = Begins.WhileActive, work = { awaitCancellation() }, onEnd = ::note)
        steps.runAll()
        assertEquals(listOf("threw bug", "never ran"), said.sortedDescending())
        assertTrue(together.isCancelled && other.isCancelled)
    }

    @Test
    fun aCancellationTheBodyThrewItselfIsACancellation_notAFailureOfTheScope() {
        val job = scope.startOwed(begins = Begins.WhileActive, work = { throw CancellationException("its own") }, onEnd = ::note)
        steps.runAll()
        assertEquals(listOf("cancelled"), said)
        assertTrue(job.isCancelled)
        assertTrue(parent.isActive)
        assertEquals(emptyList(), uncaught)
    }

    @Test
    fun anEndThatThrowsReachesTheScope_andOneAfterABodyThatThrewGoesWithThatThrow() {
        scope.startOwed(begins = Begins.WhileActive, work = { ran++ }) {
            note(it)
            throw IllegalStateException("end")
        }
        steps.runAll()
        assertEquals("end", uncaught.single().message)
        uncaught.clear()
        scope.startOwed(begins = Begins.WhileActive, work = { throw IllegalStateException("body") }) {
            note(it)
            throw IllegalStateException("end")
        }
        steps.runAll()
        assertEquals("body", uncaught.single().message)
        assertEquals(
            "end",
            uncaught
                .single()
                .suppressedExceptions
                .single()
                .message,
        )
        assertEquals(listOf("returned", "threw body"), said)
    }

    @Test
    fun workStartedFromAnEndOfACancelledScopeSaysItsEndToo() {
        scope.cancel()
        scope.startOwed(begins = Begins.WhileActive, work = { ran++ }) { outer ->
            note(outer)
            scope.startOwed(begins = Begins.WhileActive, work = { ran++ }, onEnd = ::note)
        }
        steps.runAll()
        assertEquals(0, ran)
        assertEquals(listOf("never ran", "never ran"), said)
    }

    /** Something the work holds, whose release is [releasing]. */
    private fun held(releasing: suspend () -> Unit) = takeOnce(this) { releasing() }

    @Test
    fun whatTheWorkHoldsIsDroppedBeforeItsEnd_alsoWhenTheBodyNeverRan() {
        val job = scope.startOwed(holds = held { said += "dropped" }, begins = Begins.WhileActive, work = { ran++ }, onEnd = ::note)
        job.cancel()
        steps.runAll()
        assertEquals(0, ran)
        assertEquals(listOf("dropped", "never ran"), said)
        said.clear()
        scope.startOwed(holds = held { said += "dropped" }, begins = Begins.WhileActive, work = { said += "ran" }, onEnd = ::note)
        steps.runAll()
        assertEquals(listOf("ran", "dropped", "returned"), said)
    }

    @Test
    fun theEndWaitsForADropThatWaits() {
        val closed = CompletableDeferred<Unit>()
        scope.startOwed(holds = held { closed.await() }, begins = Begins.WhileActive, work = { ran++ }, onEnd = ::note)
        steps.runAll()
        assertEquals(1, ran)
        assertEquals(emptyList(), said)
        closed.complete(Unit)
        steps.runAll()
        assertEquals(listOf("returned"), said)
    }

    @Test
    fun aDropThatThrowsIsTheEnd_andReachesTheScope() {
        scope.startOwed(
            holds = held { throw IllegalStateException("close") },
            begins = Begins.WhileActive,
            work = { ran++ },
            onEnd = ::note,
        )
        steps.runAll()
        assertEquals(listOf("threw close"), said)
        assertEquals("close", uncaught.single().message)
    }

    @Test
    fun anObjectThatIsBothBlocksAlwaysBeginsAndSaysOneEnd() {
        fun owed(work: suspend () -> Unit) =
            object : OwedWork {
                override suspend fun work() = work()

                override fun onEnd(how: WorkEnd) = note(how)
            }
        scope.startOwed(owed { ran++ })
        steps.runAll()
        scope.startOwed(owed { throw IllegalStateException("bug") })
        steps.runAll()
        assertEquals("bug", uncaught.single().message)
        val job =
            scope.startOwed(
                owed {
                    ran++
                    yield()
                    ran++
                },
            )
        job.cancel()
        steps.runAll()
        assertEquals(2, ran)
        assertEquals(listOf("returned", "threw bug", "cancelled"), said)
        assertTrue(job.isCancelled)
    }

    @Test
    fun joiningTheJobFindsTheEndSaid() =
        runTest {
            var ends = 0
            val job = startOwed(begins = Begins.WhileActive, work = { awaitCancellation() }) { ends++ }
            job.cancel()
            job.join()
            assertEquals(1, ends)
        }
}

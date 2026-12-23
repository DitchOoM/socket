package com.ditchoom.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A start that its dispatcher refuses says one end, throws nothing and leaves no job behind. */
class StartOwedRefusedTests {
    /** Takes no work, as a loop or a worker that was closed. */
    private object Refuses : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ): Unit = throw IllegalStateException("closed")
    }

    /** Cannot even say whether it would, as a main dispatcher that is not there. */
    private object NotThere : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = throw IllegalStateException("no such thread")

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ): Unit = throw IllegalStateException("no such thread")
    }

    private val uncaught = ArrayList<Throwable>()
    private val said = ArrayList<String>()

    /** What [start] did on each such dispatcher, once its job is over. */
    private fun refused(
        vararg expected: String,
        start: CoroutineScope.() -> Job,
    ) = runTest {
        for (gone in listOf(Refuses, NotThere)) {
            said.clear()
            val parent = SupervisorJob()
            val job = CoroutineScope(parent + gone + CoroutineExceptionHandler { _, thrown -> uncaught += thrown }).start()
            job.join()
            assertEquals(expected.toList(), said, "on $gone")
            assertTrue(job.isCancelled)
            assertTrue(parent.isActive)
            assertEquals(0, parent.children.count(), "jobs left")
            assertEquals(emptyList(), uncaught)
        }
    }

    @Test
    fun workThatNeedNotBeginNeverRan() =
        refused("never ran") {
            startOwed(begins = Begins.WhileActive, work = { said += "ran" }) { note(it) }
        }

    @Test
    fun workThatMustBeginDoes_andFindsItsJobOver() =
        refused("ran, active: false", "cancelled") {
            startOwed(begins = Begins.Always, work = {
                said += "ran, active: ${currentCoroutineContext().isActive}"
                yield()
                said += "went on"
            }) { note(it) }
        }

    @Test
    fun whatTheWorkHoldsIsGivenBack_alsoByAReleaseThatWaits() =
        refused("released it", "never ran") {
            val held =
                takeOnce("it") {
                    yield()
                    said += "released $it"
                }
            startOwed(held, begins = Begins.WhileActive, work = { said += "ran" }) { note(it) }
        }

    @Test
    fun anObjectThatIsBothBlocksBegins() =
        refused("ran", "returned") {
            startOwed(
                object : OwedWork {
                    override suspend fun work() {
                        said += "ran"
                    }

                    override fun onEnd(how: WorkEnd) = note(how)
                },
            )
        }

    private fun note(how: WorkEnd) {
        said +=
            when (how) {
                WorkEnd.Returned -> "returned"
                WorkEnd.NeverRan -> "never ran"
                is WorkEnd.Cancelled -> "cancelled"
                is WorkEnd.Threw -> "threw ${how.thrown.message}"
            }
    }
}

package com.ditchoom.io

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** An element of an [Unclaimed] has one owner in every order. The test's dispatcher runs nothing until it is told, which is what forces them. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnclaimedTests {
    private val here = Unclaimed<String>()

    private fun TestScope.taking() = async { here.next({ it }, { "over" }) }

    @Test
    fun aTakerThatIsCancelledAsItIsWokenLeavesTheElement() =
        runTest {
            val first = taking()
            runCurrent()
            here.offer("a")
            here.offer("b")
            first.cancel()
            runCurrent()
            assertEquals("a", here.take())
            assertEquals("b", here.take())
        }

    @Test
    fun aTakerThatIsCancelledAsItIsWokenPassesTheWordOn() =
        runTest {
            val first = taking()
            val second = taking()
            runCurrent()
            here.offer("a")
            first.cancel()
            runCurrent()
            assertTrue(second.isCompleted, "an element waits, and so does a taker")
            assertEquals("a", second.await())
        }

    @Test
    fun oneWordForTwoElementsWakesBothTakers() =
        runTest {
            val first = taking()
            val second = taking()
            runCurrent()
            here.offer("a")
            here.offer("b")
            runCurrent()
            assertEquals(setOf("a", "b"), setOf(first.await(), second.await()))
        }

    @Test
    fun aCancelledTakerTakesNothingThatIsThereAlready() =
        runTest {
            here.offer("a")
            val late =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    cancel()
                    here.take()
                }
            late.join()
            assertEquals("a", here.take())
        }

    @Test
    fun aTimeLimitThatPassesAsAnElementComesLeavesIt() =
        runTest {
            val first = async { withTimeoutOrNull(10.milliseconds) { here.awaitReady() } }
            runCurrent()
            testScheduler.advanceTimeBy(10.milliseconds)
            here.offer("a")
            runCurrent()
            first.await()
            assertEquals("a", here.take())
        }

    @Test
    fun whatIsHereIsTakenBeforeTheEndAndEveryTakerHearsTheEnd() =
        runTest {
            val waiting = List(3) { taking() }
            runCurrent()
            here.offer("a")
            here.close()
            assertEquals(Offered.Closed, here.offer("b"))
            assertFalse(here.isOver)
            runCurrent()
            assertEquals(listOf("a", "over", "over"), waiting.map { it.await() }.sorted())
            assertTrue(here.isOver)
            assertFailsWith<ClosedReceiveChannelException> { here.take() }
        }

    @Test
    fun theCauseOfTheCloseReachesEveryTaker() =
        runTest {
            val waiting = List(2) { async { runCatching { here.take() } } }
            runCurrent()
            here.close(IllegalStateException("gone"))
            runCurrent()
            for (taker in waiting) assertEquals("gone", taker.await().exceptionOrNull()?.message)
            assertFailsWith<IllegalStateException> { here.take() }
        }

    @Test
    fun aPollWaitsForNothing() {
        assertEquals("none", here.poll({ it }, { "none" }))
        here.offer("a")
        assertEquals("a", here.poll({ it }, { "none" }))
    }
}

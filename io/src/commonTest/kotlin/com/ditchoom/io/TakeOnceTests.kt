package com.ditchoom.io

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A [TakeOnce] gives its thing to one taker, or releases it once. */
class TakeOnceTests {
    private class Link

    private val link = Link()
    private var releases = 0
    private val once = takeOnce(link) { releases++ }

    private fun found(once: TakeOnce<Link>): String =
        once.take(got = { if (it === link) "got it" else "another" }, before = { "taken before" }, dropped = { "dropped" })

    @Test
    fun theFirstTakerHasIt_andADropAfterThatReleasesNothing() =
        runTest {
            assertEquals("got it", found(once))
            assertEquals("taken before", found(once))
            once.drop()
            once.drop()
            assertEquals(0, releases)
            assertEquals("taken before", found(once))
        }

    @Test
    fun aDropReleasesItOnce_andATakerAfterThatFindsItDropped() =
        runTest {
            once.drop()
            once.drop()
            assertEquals(1, releases)
            assertEquals("dropped", found(once))
        }

    @Test
    fun aDropperThatWasCancelledReleasesItToTheEnd() =
        runTest {
            val closing = CompletableDeferred<Unit>()
            val slow =
                takeOnce(link) {
                    yield()
                    closing.await()
                    releases++
                }
            val dropping = launch(start = CoroutineStart.UNDISPATCHED) { slow.drop() }
            launch { closing.complete(Unit) }
            dropping.cancelAndJoin()
            assertEquals(1, releases)
        }

    @Test
    fun aReleaseThatThrewIsNotTriedAgain() =
        runTest {
            val bad =
                takeOnce(link) {
                    releases++
                    throw IllegalStateException("close")
                }
            assertFailsWith<IllegalStateException> { bad.drop() }
            bad.drop()
            assertEquals(1, releases)
            assertEquals("dropped", found(bad))
        }

    @Test
    fun workThatTookWhatItHoldsKeepsIt_andWorkThatNeverRanLeavesItReleased() =
        runTest {
            val steps = ArrayList<String>()
            startOwed(
                holds = once,
                begins = Begins.WhileActive,
                work = { once.take({ steps += "took it" }, { }, { }) },
            ) { steps += "ended" }.join()
            assertEquals(0, releases)
            val unrun = takeOnce(link) { releases++ }
            startOwed(holds = unrun, begins = Begins.WhileActive, work = { steps += "ran" }) { steps += "ended" }.cancelAndJoin()
            assertEquals(1, releases)
            assertEquals(listOf("took it", "ended", "ended"), steps)
        }
}

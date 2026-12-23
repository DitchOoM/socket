@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What a block made and could not hand to its caller is released once, and what reached the caller is never touched. */
class HeldUntilReturnedTests {
    private class Opened {
        var releases = 0
    }

    /** Runs [within] with a block that makes [opened] and has its own caller cancelled before it returns. */
    private fun cancelledAsItReturns(within: suspend (block: suspend () -> Opened) -> Opened) =
        runTest {
            val opened = Opened()
            var answered = false
            val calling =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val caller: Job = currentCoroutineContext().job
                    heldUntilReturned<Opened, Opened>({ it.releases++ }) { hold ->
                        within {
                            opened.also { hold(it) }.also { caller.cancel() }
                        }
                    }
                    answered = true
                }
            calling.join()
            assertEquals(false, answered, "the cancelled call answered")
            assertEquals(1, opened.releases)
        }

    @Test
    fun aCancelAsATimedBlockReturnsReleasesWhatItMade() = cancelledAsItReturns { block -> withTimeout(5.seconds) { block() } }

    @Test
    fun aCancelAsABlockInAnotherContextReturnsReleasesWhatItMade() =
        cancelledAsItReturns { block -> withContext(CoroutineName("made here")) { block() } }

    @Test
    fun aCancelAsAScopeReturnsReleasesWhatItMade() = cancelledAsItReturns { block -> coroutineScope { block() } }

    @Test
    fun whatReachesTheCallerIsTheCallers() =
        runTest {
            val opened = Opened()
            val got = heldUntilReturned<Opened, Opened>({ it.releases++ }) { hold -> withTimeout(5.seconds) { opened.also { hold(it) } } }
            assertTrue(got === opened)
            assertEquals(0, opened.releases)
        }

    @Test
    fun aThrowAfterItWasMadeReleasesIt_andOneBeforeHasNothingToRelease() =
        runTest {
            val opened = Opened()
            assertFailsWith<IllegalStateException> {
                heldUntilReturned<Opened, Opened>({ it.releases++ }) { hold ->
                    hold(opened)
                    error("after")
                }
            }
            assertEquals(1, opened.releases)
            assertFailsWith<IllegalStateException> {
                heldUntilReturned<Opened, Opened>({ it.releases++ }) { error("before") }
            }
            assertEquals(1, opened.releases)
        }

    @Test
    fun aSecondThingIsRefused_andTheFirstIsReleased() =
        runTest {
            val first = Opened()
            assertFailsWith<HeldASecondThing> {
                heldUntilReturned<Opened, Unit>({ it.releases++ }) { hold ->
                    hold(first)
                    hold(Opened())
                }
            }
            assertEquals(1, first.releases)
        }
}

package com.ditchoom.socket.testkit.flight

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RingTrailTests {
    @Test
    fun aCoroutineWhoseEventsLeftTheRingStillShowsItsLastSuspension() =
        recordedBlocking {
            val trail = RingTrail(64)
            val parked = CompletableDeferred<Unit>()
            val ticked = CompletableDeferred<Unit>()
            withContext(trail.element + Dispatchers.Default) {
                coroutineScope {
                    val stuck =
                        launch(CoroutineName("stuck-reader")) {
                            parked.complete(Unit)
                            awaitCancellation()
                        }
                    parked.await()
                    val ticker =
                        launch(CoroutineName("ticker")) {
                            repeat(200) { yield() }
                            ticked.complete(Unit)
                            awaitCancellation()
                        }
                    ticked.await()
                    val text = assertIs<ResumesDump.Taken>(trail.dump()).text
                    val lines = text.lines()
                    assertTrue(lines.first().contains("dropped") && !lines.first().contains("none dropped"), lines.first())
                    val header = lines.indexOfFirst { it.startsWith("#") && " stuck-reader " in it }
                    assertTrue(header >= 0, text)
                    assertTrue(lines[header].endsWith("2 events, 0 in the ring when the dump began"), lines[header])
                    val last = lines[header + 1]
                    assertTrue(last.startsWith("  last: SUSPENDED on DefaultDispatcher-worker-") && "never resumed" in last, last)
                    stuck.cancelAndJoin()
                    ticker.cancelAndJoin()
                }
            }
        }

    @Test
    fun aFrozenRingKeepsWhatCameBeforeTheFreezeWhileItsCoroutinesGoOnAndEnd() =
        recordedBlocking {
            val trail = RingTrail(64)
            val parked = CompletableDeferred<Unit>()
            withContext(trail.element + Dispatchers.Default) {
                coroutineScope {
                    val waiting =
                        launch(CoroutineName("waiting")) {
                            parked.complete(Unit)
                            awaitCancellation()
                        }
                    parked.await()
                    trail.freeze()
                    val before = assertIs<ResumesDump.Taken>(trail.dump()).text
                    waiting.cancelAndJoin()
                    repeat(100) { yield() }
                    val after = assertIs<ResumesDump.Taken>(trail.dump()).text
                    assertEquals(recordedIn(before), recordedIn(after), "nothing recorded after the freeze: $after")
                    val block = after.lines().dropWhile { !(it.startsWith("#") && " waiting " in it) }.takeWhile { it.isNotEmpty() }
                    assertTrue(
                        block.drop(1).none { " ENDED " in it || it.contains("last: ENDED") },
                        "its end after the freeze is not kept: $block",
                    )
                    assertTrue(
                        block.any { it.startsWith("  last: SUSPENDED on DefaultDispatcher-worker-") },
                        "its last before the freeze: $block",
                    )
                }
            }
        }

    @Test
    fun aDumpNamesTheUnfinishedCoroutinesBeforeTheEndedOnesPastItsCap() =
        recordedBlocking {
            val trail = RingTrail(64)
            withContext(trail.element + Dispatchers.Default) {
                coroutineScope {
                    repeat(2_100) { launch(CoroutineName("done-$it")) { yield() } }
                }
                coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val late =
                        launch(CoroutineName("late-waiter")) {
                            parked.complete(Unit)
                            awaitCancellation()
                        }
                    parked.await()
                    val text = assertIs<ResumesDump.Taken>(trail.dump()).text
                    assertTrue(
                        text.lines().any { it.startsWith("#") && " late-waiter " in it },
                        "the unfinished one is named: ${text.take(2_000)}",
                    )
                    late.cancelAndJoin()
                }
            }
        }

    private fun recordedIn(dump: String): String =
        dump
            .lines()
            .first()
            .substringAfter("events, ")
            .substringBefore(" recorded")
}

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
}

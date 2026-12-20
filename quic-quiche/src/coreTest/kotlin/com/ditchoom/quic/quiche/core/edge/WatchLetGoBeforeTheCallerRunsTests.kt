package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.quiche.core.observe.OpId
import kotlinx.coroutines.DisposableHandle
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours

/**
 * A parked call watches its caller's job by a handle in the job's handler list, which the loop lets go when it answers.
 * The loop answers from its own thread, and the caller runs the moment it is resumed: a caller that parks its next call
 * before the loop let the last handle go makes a successor of it, and removing a node that has a live successor makes the
 * kotlinx removal marker for that successor, 16 B on the loop for each echo (CI 49362577386: loop 15.2 B/op against a gate
 * of 8). Letting the handle go before resuming leaves no interleaving in which the caller's next watch exists first. Here
 * the caller's run is the interleaving point: it looks at the handle at the moment it is resumed.
 */
class WatchLetGoBeforeTheCallerRunsTests {
    private class Watch : DisposableHandle {
        var letGo = false

        override fun dispose() {
            letGo = true
        }
    }

    private class Caller<A>(
        private val onResumed: () -> Unit,
    ) : Continuation<A> {
        override val context: CoroutineContext = EmptyCoroutineContext

        override fun resumeWith(result: Result<A>) = onResumed()
    }

    @Test
    fun aReadsAnswerLetsItsWatchGoBeforeItsCallerRuns() {
        val watch = Watch()
        var letGoWhenResumed: Boolean? = null
        val caller = Caller<ReadNext> { letGoWhenResumed = watch.letGo }
        ReadHold.Waiting(caller, 1.hours, OpId(1), ReadWant.frame(1), 0, ReadCancels {}).also { it.watching(watch) }.answered(ReadNext.Busy)
        assertEquals(true, letGoWhenResumed, "the caller ran with the read's watch still in its job's list")
    }

    @Test
    fun aSendersAnswerLetsItsWatchGoBeforeItsCallerRuns() {
        val watch = Watch()
        var letGoWhenResumed: Boolean? = null
        val caller = Caller<StreamRoom> { letGoWhenResumed = watch.letGo }
        OutboxSender.Waiting(caller, OutboxWants.Room, 1.hours, 0, watch).answered(StreamRoom.DeadlinePassed)
        assertEquals(true, letGoWhenResumed, "the caller ran with the send's watch still in its job's list")
    }

    @Test
    fun aSendersCancellationLetsItsWatchGoBeforeItsCallerRuns() {
        val watch = Watch()
        var letGoWhenResumed: Boolean? = null
        val caller = Caller<StreamRoom> { letGoWhenResumed = watch.letGo }
        OutboxSender.Waiting(caller, OutboxWants.Room, 1.hours, 0, watch).cancelled()
        assertEquals(true, letGoWhenResumed, "the caller ran with the send's watch still in its job's list")
    }
}

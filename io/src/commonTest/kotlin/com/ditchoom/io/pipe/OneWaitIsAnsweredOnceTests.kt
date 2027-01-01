@file:OptIn(InternalIoApi::class, InternalCoroutinesApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A reader is woken, goes on and waits again while the thread of its first wait is still inside [LookWait.await]: that thread must see that
 * its own wait was answered, though the same continuation waits again. Taken for its own, the reader ran on from its first wait, with the
 * locals of then: a body's count lost what it had counted meanwhile.
 */
class OneWaitIsAnsweredOnceTests {
    /** A context asked for its job between a wait's publication and its last look; [between] runs there, once. */
    private class Between(
        private val job: Job,
    ) : AbstractCoroutineContextElement(Between) {
        companion object : CoroutineContext.Key<Between>

        var between: () -> Unit = {}
        private var asked = 0

        // The first question of a wait is the watch's, before the wait is published; the second is after it.
        override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? {
            if (key !== Job) return super.get(key)
            if (++asked == 2) between()
            @Suppress("UNCHECKED_CAST")
            return job as E
        }
    }

    @Test
    fun aWaitThatWasAnsweredIsNotTakenBackThoughItsReaderWaitsAgain() {
        val waits = LookWait()
        // Its news wakes nobody here: the test does, so the order is the test's.
        val inbox = PieceInbox(VirtualClock())
        val context = Between(Job())
        val seen = ArrayList<Int>()
        context.between = {
            // Another thread wakes the reader, which counts one and waits again; then there is news, and nobody was woken for it yet.
            waits.wake()
            inbox.ended(End.PeerFinished)
        }
        val reader: suspend () -> Unit = {
            var count = 0
            while (count < 2) {
                waits.await(inbox).let { }
                count++
                seen += count
            }
        }
        reader.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = context

                override fun resumeWith(result: Result<Unit>) = result.getOrThrow()
            },
        )
        assertEquals(listOf(1), seen, "the second wait is not over")
        waits.wake()
        assertEquals(listOf(1, 2), seen)
    }
}

package com.ditchoom.quic.quiche.core.edge

import kotlinx.coroutines.Dispatchers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * The dispatcher the allocation tests resume their callers on is called by the loop's thread, and a loop only waits in
 * its poller (the alpha09 dry run's LoopBlockingError: the loop thread parked inside the old dispatcher's blocking put).
 * So handing it a task never parks the thread that hands it, full or not.
 */
class ArrayQueueDispatcherTests {
    @Test
    fun aFullDispatcherFailsTheLoopThatHandsItATaskInsteadOfParkingIt() {
        val dispatcher = ArrayQueueDispatcher("full-dispatcher-consumer")
        val busy = CountDownLatch(1)
        val outcome = AtomicReference<Throwable?>()
        val handing =
            Thread({
                try {
                    dispatcher.dispatch(Dispatchers.Default, Runnable { })
                } catch (e: Throwable) {
                    outcome.set(e)
                }
            }, "full-dispatcher-hander")
        try {
            // The consumer holds the first task, so nothing it is handed after that leaves the queue.
            dispatcher.dispatch(Dispatchers.Default, Runnable { busy.await() })
            while (dispatcher.depth != 0) Thread.onSpinWait()
            repeat(ArrayQueueDispatcher.CAPACITY) { dispatcher.dispatch(Dispatchers.Default, Runnable { }) }
            assertEquals(ArrayQueueDispatcher.CAPACITY, dispatcher.depth)

            handing.start()
            // A parked thread is WAITING and one that was refused is TERMINATED: the thread's state says which, with no wait to size.
            while (handing.state != Thread.State.WAITING && handing.state != Thread.State.TERMINATED) Thread.onSpinWait()
            assertEquals(Thread.State.TERMINATED, handing.state, "the thread that handed a full dispatcher a task was parked")
            assertSame(
                IllegalStateException::class.java,
                outcome.get()?.javaClass,
                "a full dispatcher refuses the task it cannot take",
            )
        } finally {
            handing.interrupt()
            busy.countDown()
            dispatcher.close()
        }
    }
}

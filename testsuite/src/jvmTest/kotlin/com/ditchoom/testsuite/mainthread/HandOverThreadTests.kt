package com.ditchoom.testsuite.mainthread

import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals

/** Whoever hands work to a [HandOverThread] waits for nobody, also when the thread is being ended meanwhile. */
class HandOverThreadTests {
    @Test
    fun workIsTakenWhileTheThreadIsBusyAndWhenItIsOverAndRunsInOrderUntilTheClose() {
        val busy = CountDownLatch(1)
        val go = CountDownLatch(1)
        val ran = ArrayList<Int>()
        var runner = Thread.currentThread()
        val main = HandOverThread { Thread(it).also { made -> runner = made } }
        main.execute {
            busy.countDown()
            go.await()
        }
        busy.await()
        // This thread hands over and closes while the other one cannot take part.
        main.execute { ran += 1 }
        main.execute { ran += 2 }
        main.close()
        main.execute { ran += 3 }
        go.countDown()
        runner.join()
        main.execute { ran += 4 }
        assertEquals(listOf(1, 2), ran)
    }
}

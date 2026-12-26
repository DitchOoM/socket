@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** [OpenPreparation]: what it makes is never made on the caller's thread, and once ready an open dispatches nothing. */
class OpenPreparationTests {
    /** A caller with one thread of its own, as a main thread is. */
    private fun <T> onACallersThread(block: suspend (Thread) -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        try {
            return runBlocking { withContext(executor.asCoroutineDispatcher()) { block(Thread.currentThread()) } }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun theFirstOpenPreparesOffTheCallersThreadAndLaterOpensDispatchNothing() {
        val madeOn = CopyOnWriteArrayList<Thread>()
        val preparation =
            OpenPreparation {
                madeOn += Thread.currentThread()
                Prepared.Ready
            }
        onACallersThread { caller ->
            assertSame(Prepared.Ready, preparation.ensure())
            assertEquals(1, madeOn.size)
            assertNotSame(caller, madeOn.single(), "the preparation ran on the caller's thread")
            assertSame(caller, Thread.currentThread(), "the caller goes on where it was")
            // Ready: a dispatcher that counts what it is given sees no dispatch for the opens that follow.
            val dispatches = CountingDispatcher(coroutineContext[ContinuationInterceptor]!!)
            withContext(dispatches) {
                val before = dispatches.count
                repeat(3) { assertSame(Prepared.Ready, preparation.ensure()) }
                assertEquals(before, dispatches.count, "a ready preparation dispatched")
            }
            assertEquals(1, madeOn.size, "a ready preparation was made again")
        }
    }

    @Test
    fun aPreparationThatIsNotReadyIsMadeAgainAtTheNextOpenOffTheCallersThread() {
        val answers = mutableListOf(Prepared.NoRoom, Prepared.Again, Prepared.Ready)
        val madeOn = CopyOnWriteArrayList<Thread>()
        val preparation =
            OpenPreparation {
                madeOn += Thread.currentThread()
                answers.removeAt(0)
            }
        onACallersThread { caller ->
            assertSame(Prepared.NoRoom, preparation.ensure())
            assertSame(Prepared.Again, preparation.ensure())
            assertSame(Prepared.Ready, preparation.ensure())
            assertSame(Prepared.Ready, preparation.ensure())
            assertEquals(3, madeOn.size)
            madeOn.forEach { assertNotSame(caller, it) }
        }
    }

    /** An app may block all of Dispatchers.IO in calls that wait for the first connection of the process, and so for this. */
    @Test
    fun anOpenIsPreparedWhileEveryThreadOfTheIoDispatcherIsHeld() {
        val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
        val allHeld = CountDownLatch(threads)
        val prepared = CountDownLatch(1)
        val holders =
            List(threads) {
                CoroutineScope(Dispatchers.IO).launch {
                    allHeld.countDown()
                    prepared.await()
                }
            }
        allHeld.await()
        val preparation = OpenPreparation { Prepared.Ready }
        val opened = FutureTask { onACallersThread { preparation.ensure() } }
        Thread(opened).start()
        try {
            assertSame(Prepared.Ready, opened.get(30, TimeUnit.SECONDS))
        } finally {
            prepared.countDown()
        }
        runBlocking { holders.joinAll() }
    }
}

/** [inner], counting every dispatch it is asked for. */
private class CountingDispatcher(
    private val inner: ContinuationInterceptor,
) : kotlinx.coroutines.CoroutineDispatcher() {
    @Volatile
    var count = 0

    override fun dispatch(
        context: kotlin.coroutines.CoroutineContext,
        block: Runnable,
    ) {
        count++
        (inner as kotlinx.coroutines.CoroutineDispatcher).dispatch(context, block)
    }
}

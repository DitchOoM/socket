package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.core.testing.StillClock
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** The handler pool on its own threads: lazy start and stop, connection-serial steps, a blocked handler's reach. */
class HandlerPoolThreadTests {
    private fun threadsNamed(prefix: String): List<Thread> = Thread.getAllStackTraces().keys.filter { it.name.startsWith("$prefix-") }

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() >= until) fail(what) // the hang guard: nothing asserts how long the wait took
            Thread.sleep(5)
        }
    }

    @Test
    fun noThreadStartsBeforeTheFirstUseAndTheThreadsEndOnceTheStoppedPoolHasNoUse() {
        val name = "pool-life-${System.nanoTime()}"
        val pool = HandlerPool(HandlerThreads.Own(2), name, ::testContained, clock = StillClock)
        val outbox = HandlerOutbox()
        pool.lane(outbox, LaneName("unused"))
        assertEquals(0, threadsNamed(name).size, "a pool nobody entered starts no thread")
        assertEquals(Entered.Entered, pool.enter())
        waitFor("both threads start, off this thread") { threadsNamed(name).size == 2 && pool.liveThreads() == 2 }
        pool.stop()
        assertIs<PoolLife.Stopping>(pool.life())
        assertEquals(2, threadsNamed(name).size, "a use still running keeps the threads")
        pool.leave()
        assertIs<PoolLife.Stopped>(pool.life())
        waitFor("both threads end") { threadsNamed(name).isEmpty() && pool.liveThreads() == 0 }
    }

    @Test
    fun twoStepsOfOneConnectionNeverOverlapWhateverThreadResumesThem() =
        recordedBlocking {
            val pool = HandlerPool(HandlerThreads.Own(HandlerPool.SERVER_THREADS), "pool-serial", ::testContained, clock = StillClock)
            val outbox = HandlerOutbox()
            val overlaps = AtomicInteger()
            val lanes =
                List(CONNECTIONS) {
                    pool.enter()
                    pool.lane(outbox, LaneName("c$it"))
                }
            val inside = List(CONNECTIONS) { AtomicInteger() }
            val work =
                lanes.mapIndexed { i, lane ->
                    launch {
                        withContext(lane) {
                            List(STREAMS) {
                                launch {
                                    repeat(STEPS) {
                                        if (inside[i].incrementAndGet() != 1) overlaps.incrementAndGet()
                                        Thread.onSpinWait()
                                        inside[i].decrementAndGet()
                                        // Every other step resumes from another thread, the others from the holder.
                                        if (it % 2 == 0) yield() else withContext(Dispatchers.Default) { }
                                    }
                                }
                            }.joinAll()
                        }
                    }
                }
            work.joinAll()
            assertEquals(0, overlaps.get(), "steps of one connection ran at the same time")
            repeat(CONNECTIONS) { pool.leave() }
            pool.stop()
        }

    /**
     * The loop's side against four real workers: a loop thread makes passes that queue steps of 16 connections, while
     * another thread queues steps of the same connections from outside any pass. Every step runs once, and no two steps
     * of one connection overlap.
     */
    @Test
    fun stepsALoopQueuesInItsPassesRunOnceAndSeriallyAgainstRealWorkers() {
        val pool = HandlerPool(HandlerThreads.Own(HandlerPool.SERVER_THREADS), "pool-loop", ::testContained, clock = StillClock)
        val outbox = HandlerOutbox()
        val lanes =
            List(LOOP_LANES) {
                pool.enter()
                pool.lane(outbox, LaneName("c$it"))
            }
        val inside = List(LOOP_LANES) { AtomicInteger() }
        val overlaps = AtomicInteger()
        val ran = AtomicLong()

        fun stepOf(i: Int) =
            Runnable {
                if (inside[i].incrementAndGet() != 1) overlaps.incrementAndGet()
                Thread.onSpinWait()
                inside[i].decrementAndGet()
                ran.incrementAndGet()
            }
        val loop =
            Thread {
                repeat(PASSES) {
                    outbox.begin()
                    for (i in lanes.indices) repeat(PER_PASS) { lanes[i].dispatch(EmptyCoroutineContext, stepOf(i)) }
                    outbox.end()
                }
            }
        val other = Thread { repeat(PASSES) { for (i in lanes.indices) lanes[i].dispatch(EmptyCoroutineContext, stepOf(i)) } }
        loop.start()
        other.start()
        loop.join()
        other.join()
        val expected = PASSES.toLong() * LOOP_LANES * (PER_PASS + 1)
        waitFor("every queued step runs: ${ran.get()} of $expected") { ran.get() == expected }
        assertEquals(0, overlaps.get(), "steps of one connection ran at the same time")
        lanes.forEach { assertIs<LaneClaim.Idle>(it.claimNow()) }
        repeat(LOOP_LANES) { pool.leave() }
        pool.stop()
    }

    /**
     * One blocked handler on a pool of [HandlerPool.SERVER_THREADS] threads: every other connection finishes all
     * [STEPS] of its steps, each resumed from another thread, while the blocked handler still holds its thread.
     * Progress is counted against a fixed amount of work, never against a wall-clock window.
     */
    @Test
    fun aBlockedHandlerHoldsUpOnlyItsOwnConnection() =
        recordedBlocking {
            val pool = HandlerPool(HandlerThreads.Own(HandlerPool.SERVER_THREADS), "pool-blocked-one", ::testContained, clock = StillClock)
            assertOnlyItsOwnHeldUp(stepsBehindOneBlocked(pool, LIVENESS_BOUND_MS))
            pool.stop()
        }

    /**
     * The CI misses of runs 47709946702 and 47837131284: the check counted `delay` ticks in a 500 ms window, and the
     * timer thread every tick resumes from ran slow (macOS stretched a 400 ms sleep on it past the whole window, so
     * both pools ticked 0 or 1 times). The check no longer reads the timer: with the timer thread held for the whole
     * check, it still passes.
     */
    @Test
    fun aTimerStallIsNotBlamedOnTheBlockedHandler() =
        recordedBlocking {
            val pool =
                HandlerPool(HandlerThreads.Own(HandlerPool.SERVER_THREADS), "pool-stalled-timer", ::testContained, clock = StillClock)
            assertOnlyItsOwnHeldUp(withTheTimerHeld { stepsBehindOneBlocked(pool, LIVENESS_BOUND_MS) })
            pool.stop()
        }

    /**
     * The control: on a pool of one thread the blocked handler holds the only thread, so no other connection runs a
     * single step before it lets go, however long the check waits, and the check says so.
     */
    @Test
    fun onOneThreadTheBlockedHandlerHoldsUpEveryConnectionAndTheCheckSaysSo() =
        recordedBlocking {
            val pool = HandlerPool(HandlerThreads.Own(1), "pool-one-thread", ::testContained, clock = StillClock)
            val steps = stepsBehindOneBlocked(pool, CONTROL_WAIT_MS)
            assertEquals(0L, steps.max(), "a step ran on the one thread the blocked handler holds")
            val failure = assertFailsWith<AssertionError> { assertOnlyItsOwnHeldUp(steps) }
            assertContains(failure.message.orEmpty(), "a connection behind no blocked handler stopped")
            pool.stop()
        }

    /** [steps] are each unblocked connection's steps, counted while the blocked handler still held its thread. */
    private fun assertOnlyItsOwnHeldUp(steps: List<Long>) {
        val fewest = steps.min()
        assertEquals(
            STEPS.toLong(),
            fewest,
            "a connection behind no blocked handler stopped at $fewest of $STEPS steps while the handler was blocked",
        )
    }

    /**
     * Holds the thread `delay` resumes from while [body] runs. [pause] is what the held coroutine waits on before it
     * holds: a `delay` that has already elapsed when it is armed resumes the coroutine on the thread that started it,
     * which is the test's own thread (run 48051550910 held that one, and nothing was left to release it), so a pause
     * that returns on the starting thread is repeated until one resumes elsewhere.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun <T> withTheTimerHeld(
        pause: suspend () -> Unit = { delay(1) },
        body: suspend () -> T,
    ): T {
        val held = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val starter = Thread.currentThread()
        GlobalScope.launch(Dispatchers.Unconfined) {
            do pause() while (Thread.currentThread() === starter)
            held.countDown()
            // Bounded: a hold that is never let go ends the check, it does not park a thread for the CI step's limit.
            letGo.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)
        }
        assertTrue(held.await(10, TimeUnit.SECONDS), "the timer thread is held")
        try {
            return body()
        } finally {
            letGo.countDown()
        }
    }

    /**
     * The forced interleaving of run 48051550910: the first pause returns at once on the starting thread, as a
     * `delay(1)` does when 1 ms passes before it is armed. The hold must not take the starting thread, and must
     * still hold another one.
     */
    @Test
    fun aPauseThatReturnsOnTheStartingThreadDoesNotHoldTheStartingThread() {
        val outcome = AtomicReference<Thread?>(null)
        val first = AtomicInteger()
        val runner =
            Thread {
                recordedBlocking {
                    withTheTimerHeld(pause = { if (first.getAndIncrement() > 0) delay(1) }) {
                        outcome.set(Thread.currentThread())
                    }
                }
            }
        runner.isDaemon = true
        runner.start()
        runner.join(TimeUnit.SECONDS.toMillis(30))
        assertTrue(!runner.isAlive, "the starting thread was held by its own timer hold ")
        assertEquals(runner, outcome.get(), "the body ran on the starting thread")
        assertTrue(first.get() > 1, "the pause was repeated after it returned on the starting thread")
    }

    /**
     * On [pool], the first of [CONNECTIONS] connections' handler blocks; once it holds its thread, each other
     * connection's one handler runs [STEPS] steps, each resumed from a [Dispatchers.Default] thread. Returns each
     * other connection's steps once all finished or [waitMs] passed, counted before the blocked handler lets go.
     */
    private suspend fun stepsBehindOneBlocked(
        pool: HandlerPool,
        waitMs: Long,
    ): List<Long> =
        kotlinx.coroutines.coroutineScope {
            val outbox = HandlerOutbox()
            val lanes =
                List(CONNECTIONS) {
                    pool.enter()
                    pool.lane(outbox, LaneName("c$it"))
                }
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blocked =
                launch(lanes[0]) {
                    holding.countDown()
                    release.await()
                }
            assertTrue(holding.await(10, TimeUnit.SECONDS), "the blocked handler holds a pool thread")
            val steps = List(CONNECTIONS - 1) { AtomicLong() }
            val finished = CountDownLatch(CONNECTIONS - 1)
            val others =
                steps.mapIndexed { i, count ->
                    launch(lanes[i + 1]) {
                        repeat(STEPS) {
                            withContext(Dispatchers.Default) { }
                            count.incrementAndGet()
                        }
                        finished.countDown()
                    }
                }
            finished.await(waitMs, TimeUnit.MILLISECONDS)
            val counted = steps.map { it.get() }
            release.countDown()
            blocked.join()
            others.joinAll()
            repeat(CONNECTIONS) { pool.leave() }
            counted
        }

    @Test
    fun asManyBlockedHandlersAsThreadsStopEveryHandlerAndTheOthersQueueOneStepPerCoroutine() =
        recordedBlocking {
            val pool = HandlerPool(HandlerThreads.Own(HandlerPool.SERVER_THREADS), "pool-blocked-all", ::testContained, clock = StillClock)
            val outbox = HandlerOutbox()
            val release = CountDownLatch(1)
            val blocked = CountDownLatch(HandlerPool.SERVER_THREADS)
            val lanes = List(CONNECTIONS) { pool.enter().let { _ -> pool.lane(outbox, LaneName("c$it")) } }
            val ticks = List(CONNECTIONS) { AtomicLong() }
            val jobs = ArrayList<Job>()
            for (i in 0 until HandlerPool.SERVER_THREADS) {
                jobs +=
                    launch(lanes[i]) {
                        blocked.countDown()
                        release.await()
                    }
            }
            try {
                assertTrue(blocked.await(10, TimeUnit.SECONDS), "every thread holds a blocked handler")
                for (i in HandlerPool.SERVER_THREADS until CONNECTIONS) jobs += ticker(lanes[i], ticks[i])
                // Every connection's first step is queued behind the held threads, and none of them ran: the documented limit.
                waitFor("every connection's first step is queued") {
                    (HandlerPool.SERVER_THREADS until CONNECTIONS).all { lanes[it].pending() >= 1 }
                }
                assertEquals(0L, ticks.sumOf { it.get() }, "a handler ran while every pool thread was held")
                for (i in HandlerPool.SERVER_THREADS until CONNECTIONS) {
                    // Each connection's one coroutine was resumed from the timer thread, again and again: one step waits for it.
                    assertTrue(lanes[i].pending() <= 1, "connection $i queued ${lanes[i].pending()} steps for its one coroutine")
                }
                release.countDown()
                waitFor("every connection runs again once the threads are free") {
                    (HandlerPool.SERVER_THREADS until CONNECTIONS).all { ticks[it].get() > 0 }
                }
                jobs.forEach { it.cancel() }
                jobs.joinAll()
                repeat(CONNECTIONS) { pool.leave() }
            } finally {
                // A failed assertion above must not leave the held handlers and the tickers running.
                release.countDown()
                jobs.forEach { it.cancel() }
            }
            pool.stop()
        }

    private fun kotlinx.coroutines.CoroutineScope.ticker(
        lane: CoroutineContext,
        ticks: AtomicLong,
    ): Job =
        launch(lane) {
            while (true) {
                delay(1)
                ticks.incrementAndGet()
            }
        }

    private companion object {
        const val CONNECTIONS = 64
        const val STREAMS = 8
        const val STEPS = 200
        const val LIVENESS_BOUND_MS = 30_000L
        const val CONTROL_WAIT_MS = 200L
        const val LOOP_LANES = 16
        const val HOLD_LIMIT_SECONDS = 60L
        const val PASSES = 2_000
        const val PER_PASS = 3
    }
}

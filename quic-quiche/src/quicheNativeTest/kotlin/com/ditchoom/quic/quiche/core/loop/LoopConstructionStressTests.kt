@file:OptIn(ObsoleteWorkersApi::class, ExperimentalAtomicApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.quic.quiche.core.edge.TrackedFactory
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.testing.ProcessThread
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.openDescriptors
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.processThreads
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.Thrown
import platform.posix.usleep
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.native.concurrent.Future
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Client loops made and stopped on Kotlin/Native, each a [Worker] of its own blocked in a qnet poller (kqueue or epoll),
 * leave nothing behind: no descriptor, no loop worker, no operating-system thread, no native memory. Every wait is
 * bounded, so a stop that never completes fails instead of hanging. The races in question are forced, each by a seam
 * the set already has: a stop queued before the loop's thread runs (the set's starter), a stop that finds the loop
 * parked in its poller, a stop between a place's look at a slot and its claim of it (the factory the place allocates
 * through), and a thread the platform refused.
 */
class LoopConstructionStressTests {
    private val api = platformQuicheApi()

    /**
     * Each loop worker this test started, by id, with its name: captured at the start, so that telling a listed worker
     * apart asks the worker nothing. A listed worker may terminate at any moment, and one that has throws on any query.
     */
    private val started = AtomicReference(emptyMap<Int, String>())

    /** The termination futures of the workers started and not yet awaited: each worker's word that it ended. */
    private val terminations = AtomicReference(emptyList<Future<Unit>>())

    /** Starts a loop as a set does, and records its worker. */
    private val recording: (Loop, String) -> LoopStart = { loop, name ->
        val run = startLoopWorker(loop, name)
        while (true) {
            val seen = started.load()
            if (started.compareAndSet(seen, seen + (run.worker.id to name))) break
        }
        while (true) {
            val seen = terminations.load()
            if (terminations.compareAndSet(seen, seen + run.terminated)) break
        }
        LoopStart.Started
    }

    @Test
    fun loopsMadeAndStoppedOneAfterAnotherLeaveNothing() =
        leavesNothing {
            val factory = TrackedFactory()
            repeat(SEQUENTIAL) { round ->
                val before = openDescriptors()
                makeAndStop(factory)
                // A stop completes after the loop closed its poller and freed its memory: nothing waits on the worker.
                assertEquals(emptySet(), openDescriptors() - before, "round $round: descriptors left open by a stopped loop")
                assertEquals(0, factory.live(), "round $round: native buffers a stopped loop did not free")
            }
            listOf(factory)
        }

    @Test
    fun loopsMadeAndStoppedOnManyThreadsAtOnceLeaveNothing() =
        leavesNothing {
            val own = TrackedFactory()
            val shared = TrackedFactory()
            val set = LoopSet(SHARED_LOOPS, clock = realClock, stack = testNetStack, starter = recording)
            val placed = AtomicInt(0)
            onDrivers(DRIVERS) { driver ->
                repeat(ROUNDS) {
                    makeAndStop(own)
                    // Places race each other for the shared set's unstarted slots, and the last driver's stop races them all.
                    when (val p = set.place(shared, api)) {
                        is Placement.Placed -> placed.fetchAndAdd(1)
                        is Placement.SetClosed -> Unit
                        else -> fail("driver $driver: a place answered $p")
                    }
                }
                if (driver == DRIVERS - 1) awaitStopped(set.stop(), "the shared set")
            }
            awaitStopped(set.stop(), "the shared set, stopped again")
            assertTrue(placed.load() > 0, "no place reached the shared set before it stopped: nothing raced")
            listOf(own, shared)
        }

    /** The stop is queued before the loop's thread exists; the thread's first pass runs it. */
    @Test
    fun aStopQueuedBeforeTheLoopsThreadRunsEndsTheLoopOnItsFirstPass() =
        leavesNothing {
            val factory = TrackedFactory()
            val held = ArrayList<Pair<Loop, String>>()
            val set =
                LoopSet(1, clock = realClock, stack = testNetStack, starter = { loop, name ->
                    LoopStart.Started.also {
                        held +=
                            loop to name
                    }
                })
            assertIs<Placement.Placed>(set.place(factory, api))
            val stopped = set.stop()
            val (loop, name) = held.single()
            assertTrue(!stopped.done.single().isCompleted, "the stop completed with no thread to run it")
            assertIs<LoopStart.Started>(recording(loop, name))
            awaitStopped(stopped, name)
            assertEquals(1L, loop.counts.passes, "the queued stop ran on the loop's first pass")
            assertIs<LoopLife.Stopped>(loop.life.load())
            listOf(factory)
        }

    /** The stop reaches a loop asleep in its poller: the wake it sends, and only that, ends the wait. */
    @Test
    fun aStopReachesALoopParkedInItsPoller() =
        leavesNothing {
            val factory = TrackedFactory()
            var woken = false
            var tries = 0
            while (!woken) {
                if (++tries > PARK_TRIES) fail("in $PARK_TRIES loops no stop found its loop asleep")
                val set = LoopSet(1, clock = realClock, stack = testNetStack, starter = recording)
                val running = assertIs<Placement.Placed>(set.place(factory, api)).running
                awaitAsleep(running.loop)
                val before = running.loop.callerCounts.loopWakes
                awaitStopped(set.stop(), running.loop.name)
                woken = running.loop.callerCounts.loopWakes > before
            }
            listOf(factory)
        }

    /**
     * The set stops between a place's look at an unstarted slot and its claim of it: the loop the place made loses the
     * claim, and is stopped and started so that it frees what it holds; the place answers that the set closed.
     */
    @Test
    fun aSetStoppedWhileAPlaceMakesItsLoopFreesTheLoopThePlaceMade() =
        leavesNothing {
            val factory = TrackedFactory()
            lateinit var set: LoopSet
            val stopping = StopOnFirstAllocation(factory) { awaitStopped(set.stop(), "the set, stopped mid-place") }
            set = LoopSet(1, clock = realClock, stack = testNetStack, starter = recording)
            assertIs<Placement.SetClosed>(set.place(stopping, api), "the place's claim lost to the stop")
            assertTrue(stopping.fired, "the stop ran inside the place")
            listOf(factory)
        }

    /** A thread the platform refused never runs the loop; the set stops it at once, so it holds nothing after the place. */
    @Test
    fun aRefusedThreadLeavesNothingOnceThePlaceAnswers() =
        leavesNothing {
            val factory = TrackedFactory()
            val before = openDescriptors()
            val refused = IllegalStateException("the test refused the thread")
            val set = LoopSet(1, clock = realClock, stack = testNetStack, starter = { _, _ -> LoopStart.Refused(Thrown(refused)) })
            val placed = assertIs<Placement.ThreadRefused>(set.place(factory, api))
            assertTrue(placed.thrown.throwable === refused)
            assertEquals(emptySet(), openDescriptors() - before, "descriptors left open by a loop whose thread was refused")
            assertEquals(0, factory.live(), "native buffers held by a loop whose thread was refused")
            set.close()
            listOf(factory)
        }

    /**
     * A loop worker is listed, its loop stopped, and the worker gone from the process before the listing is looked at:
     * the look answers from the listing, as it stood, and asks the ended worker nothing.
     */
    @Test
    fun aLoopWorkerThatEndsAfterTheListingIsToldApartWithoutAskingIt() {
        val set = LoopSet(1, clock = realClock, stack = testNetStack, starter = recording)
        assertIs<Placement.Placed>(set.place(TrackedFactory(), api))
        val listed = Worker.activeWorkers
        val ours = loopWorkers(listed)
        assertEquals(1, ours.size, "the listing holds the placed loop's worker")
        awaitStopped(set.stop(), "the set")
        awaitLoopWorkersEnded()
        assertEquals(ours, loopWorkers(listed), "the listing, looked at after its loop worker ended")
    }

    private fun makeAndStop(factory: BufferFactory) {
        val set = LoopSet(1, clock = realClock, stack = testNetStack, starter = recording)
        val running = assertIs<Placement.Placed>(set.place(factory, api)).running
        awaitStopped(set.stop(), running.loop.name)
        val life = assertIs<LoopLife.Stopped>(running.loop.life.load())
        assertIs<LoopEnd.Closed>(life.end)
    }

    /**
     * Runs [body] after a warm-up loop, so that whatever the runtime makes once is made, and then, once every worker this test
     * started has told its termination, looks that the process holds no descriptor and no thread that it did not hold before [body], and
     * every factory [body] returns has had each buffer it made freed.
     */
    private fun leavesNothing(body: () -> List<TrackedFactory>) {
        testNetStack
        makeAndStop(TrackedFactory())
        awaitLoopWorkersEnded()
        val descriptors = openDescriptors()
        val threads = ownThreads()
        val factories = body()
        // Every stop the body made was awaited by its own completion, which comes after the loop closed its poller and freed its
        // memory; what is left to wait for is each worker's own termination, told by its future, and the end of its thread.
        awaitLoopWorkersEnded()
        val leftOpen = openDescriptors() - descriptors
        val leftRunning = loopWorkers()
        val newThreads = threadsStillThereBut(threads)
        val live = factories.map { it.live() }
        if (leftOpen.isEmpty() && leftRunning.isEmpty() && newThreads.isEmpty() && live.all { it == 0 }) return
        val names = leftRunning.map { started.load().getValue(it) }
        fail(
            "after the loops stopped and their workers terminated: descriptors left open $leftOpen, loop workers still running $names, " +
                "threads the body left $newThreads (before it $threads), buffers unfreed $live",
        )
    }

    /**
     * The process's threads less the collector's: Kotlin/Native starts those on demand (its finalizer processor on the
     * first object a sweep finalizes), whatever this test does.
     */
    private fun ownThreads(): List<ProcessThread> = processThreads().filterNot { it.name.startsWith(COLLECTOR_THREADS) }

    /**
     * The process's own threads that are not among [before], once there are none, or those left when that did not come. A worker tells its termination from its
     * own thread, which has still to end then: 395 of 400 looks at 8 such workers found some of them, gone a moment later. They are told apart by id and not
     * counted, because [before] may hold threads that are ending too, and each of those hid one that was left.
     */
    private fun threadsStillThereBut(before: List<ProcessThread>): List<ProcessThread> {
        val known = before.mapTo(HashSet()) { it.id }
        var left = emptyList<ProcessThread>()
        cameWithin(STOP_BOUND) {
            left = ownThreads().filterNot { it.id in known }
            left.isEmpty()
        }
        return left
    }

    /** Whether [come] answered true within [bound]: asked at once, and again every [POLL_MICROS]. */
    private fun cameWithin(
        bound: Duration,
        come: () -> Boolean,
    ): Boolean {
        val deadline = TimeSource.Monotonic.markNow() + bound
        while (!come()) {
            if (deadline.hasPassedNow()) return false
            usleep(POLL_MICROS)
        }
        return true
    }

    /** The ids of the loop workers this test started that [listed] holds; the listing is the only thing asked. */
    private fun loopWorkers(listed: List<Worker> = Worker.activeWorkers): Set<Int> {
        val ours = started.load()
        return listed.map { it.id }.filterTo(HashSet()) { it in ours }
    }

    /** Waits until every loop worker this test started has terminated, each told by its own future. */
    private fun awaitLoopWorkersEnded() {
        while (true) {
            val pending = terminations.load()
            if (pending.isEmpty()) return
            if (terminations.compareAndSet(pending, emptyList())) pending.forEach { it.result }
        }
    }

    private fun awaitStopped(
        stopped: LoopsStopped,
        what: String,
    ) {
        if (!cameWithin(STOP_BOUND) { stopped.done.all { it.isCompleted } }) fail("$what: a loop did not stop within $STOP_BOUND")
    }

    /**
     * Waits until [loop] is seen asleep in its poller: a poke wakes only a sleeping loop, and counts the wake. The loop
     * passes once and sleeps again, so the stop that follows finds it asleep unless that pass is still running.
     */
    private fun awaitAsleep(loop: Loop) {
        val slept =
            cameWithin(STOP_BOUND) {
                (loop.callerCounts.loopWakes != 0L).also { woken -> if (!woken) loop.port.poke() }
            }
        if (!slept) fail("${loop.name} never slept in its poller within $STOP_BOUND")
        usleep(PARK_MICROS)
    }

    /** Runs [body] on [count] workers at once, each told its index, and returns once all ended, bounded. */
    private fun onDrivers(
        count: Int,
        body: (Int) -> Unit,
    ) {
        val ended = AtomicInt(0)
        val failures = AtomicReference(emptyList<Throwable>())
        val gate = AtomicInt(0)
        val drivers =
            List(count) { i ->
                Worker.start(name = "loop-stress-driver-$i").also { worker ->
                    worker.executeAfter(0L) {
                        // Every driver starts together, so their places and stops overlap.
                        gate.fetchAndAdd(1)
                        while (gate.load() < count) usleep(SPIN_MICROS)
                        try {
                            body(i)
                        } catch (failure: Throwable) {
                            while (true) {
                                val seen = failures.load()
                                if (failures.compareAndSet(seen, seen + failure)) break
                            }
                        } finally {
                            ended.fetchAndAdd(1)
                        }
                    }
                }
            }
        val allEnded = cameWithin(DRIVERS_BOUND) { ended.load() >= count }
        if (!allEnded) fail("${count - ended.load()} of $count drivers still running after $DRIVERS_BOUND")
        drivers.forEach { it.requestTermination().result }
        failures.load().firstOrNull()?.let { first ->
            failures.load().drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    /** A factory that runs [onFirst] once, on its first allocation, before it allocates. */
    private class StopOnFirstAllocation(
        private val inner: BufferFactory,
        private val onFirst: () -> Unit,
    ) : BufferFactory by inner {
        var fired = false
            private set

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (!fired) {
                fired = true
                onFirst()
            }
            return inner.allocate(size, byteOrder)
        }
    }

    private companion object {
        /** The prefix of every thread Kotlin/Native's collector runs: its timer, its main thread, its finalizer processor. */
        const val COLLECTOR_THREADS = "GC "
        const val SEQUENTIAL = 64
        const val DRIVERS = 8
        const val ROUNDS = 8
        const val SHARED_LOOPS = 4
        const val PARK_TRIES = 20
        const val POLL_MICROS = 200u
        const val SPIN_MICROS = 50u
        const val PARK_MICROS = 2_000u
        val STOP_BOUND: Duration = 10.seconds
        val DRIVERS_BOUND: Duration = 60.seconds
    }
}

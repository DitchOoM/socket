package com.ditchoom.testkit.flight

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class RingTrailTests {
    /**
     * A body that starts thousands of coroutines keeps none of the ended ones, nor what their contexts reach: on CI 2,000 stopped
     * event loops stayed in memory through them and filled the heap. What the dump says of an ended coroutine stays.
     */
    @Test
    fun anEndedCoroutineIsNamedByTheTrailButNoLongerHeldByIt() =
        recordedBlocking {
            val trail = RingTrail(64)
            val reached = endedAndReached(trail)
            repeat(GC_TRIES) {
                if (reached.any { it.get() != null }) {
                    System.gc()
                    delay(20.milliseconds)
                }
            }
            val text = assertIs<ResumesDump.Taken>(trail.dump()).text
            assertTrue(reached.all { it.get() == null }, "the trail still reaches what an ended coroutine's context held: $text")
            assertTrue(text.lines().any { "#" in it && " done StandaloneCoroutine Completed: " in it }, text)
            assertTrue(text.lines().any { "#" in it && " cut StandaloneCoroutine Cancelled: " in it }, text)
        }

    /** Runs one coroutine to its end and cancels another, each with a [Reached] in its context, under [trail]. */
    private suspend fun endedAndReached(trail: RingTrail): List<WeakReference<Reached>> =
        withContext(Dispatchers.Default) {
            // A scope of its own, not the recorded test's: the test's own trail follows what runs under it.
            val scope = CoroutineScope(trail.element + Dispatchers.Default + Job())
            val done = Reached()
            val cut = Reached()
            scope.launch(CoroutineName("done") + done) { yield() }.join()
            val parked = CompletableDeferred<Unit>()
            val waiter =
                scope.launch(CoroutineName("cut") + cut) {
                    parked.complete(Unit)
                    awaitCancellation()
                }
            parked.await()
            waiter.cancelAndJoin()
            scope.cancel()
            listOf(WeakReference(done), WeakReference(cut))
        }

    private class Reached : AbstractCoroutineContextElement(Reached) {
        companion object Key : CoroutineContext.Key<Reached>
    }

    @Test
    fun aCoroutineWhoseEventsLeftTheRingStillShowsItsLastSuspension() =
        recordedBlocking {
            val trail = RingTrail(64)
            val parked = CompletableDeferred<Unit>()
            val ticked = CompletableDeferred<Unit>()
            OneThread("stuck-thread").use { stuckThread ->
                withContext(trail.element + Dispatchers.Default) {
                    coroutineScope {
                        val stuck =
                            launch(stuckThread.dispatcher + CoroutineName("stuck-reader")) {
                                parked.complete(Unit)
                                awaitCancellation()
                            }
                        parked.await()
                        stuckThread.left()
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
                        assertTrue(last.startsWith("  last: SUSPENDED on stuck-thread ") && "never resumed" in last, last)
                        stuck.cancelAndJoin()
                        ticker.cancelAndJoin()
                    }
                }
            }
        }

    @Test
    fun aFrozenRingKeepsWhatCameBeforeTheFreezeWhileItsCoroutinesGoOnAndEnd() =
        recordedBlocking {
            val trail = RingTrail(64)
            val parked = CompletableDeferred<Unit>()
            OneThread("waiting-thread").use { waitingThread ->
                withContext(trail.element + Dispatchers.Default) {
                    coroutineScope {
                        val waiting =
                            launch(waitingThread.dispatcher + CoroutineName("waiting")) {
                                parked.complete(Unit)
                                awaitCancellation()
                            }
                        parked.await()
                        waitingThread.left()
                        trail.freeze()
                        val before = assertIs<ResumesDump.Taken>(trail.dump()).text
                        waiting.cancelAndJoin()
                        waitingThread.left()
                        val after = assertIs<ResumesDump.Taken>(trail.dump()).text
                        assertEquals(recordedIn(before), recordedIn(after), "nothing recorded after the freeze: $after")
                        val block = after.lines().dropWhile { !(it.startsWith("#") && " waiting " in it) }.takeWhile { it.isNotEmpty() }
                        assertTrue(
                            block.drop(1).none { " ENDED " in it || it.contains("last: ENDED") },
                            "its end after the freeze is not kept: $block",
                        )
                        assertTrue(
                            block.any { it.startsWith("  last: SUSPENDED on waiting-thread ") },
                            "its last before the freeze: $block",
                        )
                    }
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

    @Test
    fun anEndedCoroutineWhoseThreadLeftItLastIsNamedFirstThoughItsJobCompletedFirst() =
        recordedBlocking {
            val trail = RingTrail(64)
            val held = CountDownLatch(1)
            val lone = Executors.newSingleThreadExecutor()
            val other = Executors.newSingleThreadExecutor()
            try {
                withContext(trail.element + Dispatchers.Default) {
                    // Its job completes, so the join returns, while its thread is still held inside it.
                    launch(lone.asCoroutineDispatcher() + CoroutineName("completed-first") + LeaveHeld(held)) { }.join()
                    launch(other.asCoroutineDispatcher() + CoroutineName("completed-second")) { }.join()
                    // Each single thread runs these only once it has left the coroutine before.
                    other.submit { }.get()
                    held.countDown()
                    lone.submit { }.get()
                    val text = assertIs<ResumesDump.Taken>(trail.dump()).text
                    val named =
                        text
                            .lines()
                            .filter { it.startsWith("#") }
                            .map { it.split(' ')[1] }
                            .filter { it.startsWith("completed-") }
                    val newestLeftFirst = listOf("completed-first", "completed-second")
                    assertEquals(newestLeftFirst, named, "ended ones are named by when their thread left: $text")
                }
            } finally {
                lone.shutdown()
                other.shutdown()
            }
        }

    @Test
    fun anUndispatchedCoroutineThatNeverSuspendedIsListedAsEndedNotUnfinished() =
        recordedBlocking {
            val trail = RingTrail(64)
            withContext(trail.element + Dispatchers.Default) {
                // Its thread leaves it before its job completes, so its last recorded step is SUSPENDED.
                launch(CoroutineName("undispatched-done"), start = CoroutineStart.UNDISPATCHED) { }.join()
                val parked = CompletableDeferred<Unit>()
                val waiter =
                    launch(CoroutineName("parked-waiter")) {
                        parked.complete(Unit)
                        awaitCancellation()
                    }
                parked.await()
                val text = assertIs<ResumesDump.Taken>(trail.dump()).text
                val named =
                    text
                        .lines()
                        .filter { it.startsWith("#") }
                        .map { it.split(' ')[1] }
                        .filter { it == "undispatched-done" || it == "parked-waiter" }
                assertEquals(listOf("parked-waiter", "undispatched-done"), named, "the finished one is not unfinished: $text")
                waiter.cancelAndJoin()
            }
        }

    @Test
    fun aRecorderUnderWayWhenTheRingFreezesIsCountedByTheFreezeOrNeverKept() {
        val clock = HeldClock()
        val trail = RingTrail(64, clock)
        val element = TrailElement(trail, trail.nextId())
        clock.holdNextRead()
        // Its thread leaves the coroutine and starts recording that; the ring freezes while the recording is held.
        val recorder = thread { element.restoreThreadContext(EmptyCoroutineContext, Unit) }
        clock.reading.await()
        trail.freeze()
        val atTheFreeze = trail.recorded()
        clock.release.countDown()
        recorder.join()
        assertEquals(atTheFreeze, trail.recorded(), "an event the freeze did not count was kept after it")
        val last = assertIs<LastRead.Settled>(element.last())
        assertEquals(atTheFreeze, last.events, "the coroutine's own last event agrees with the ring")
    }

    /** The monotonic clock, except that the read after [holdNextRead] waits for [release]: a recorder held mid-way. */
    private class HeldClock : EventClock {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val holding = AtomicBoolean(false)

        fun holdNextRead() = holding.set(true)

        override fun nanos(): Long {
            if (holding.compareAndSet(true, false)) {
                reading.countDown()
                release.await()
            }
            return System.nanoTime()
        }
    }

    /**
     * One named thread for a coroutine under test. It runs its tasks in turn, so once [left] returns that thread has left
     * every coroutine dispatched to it before, its suspension recorded: an ordering, where `parked.complete` inside the
     * coroutine only says it ran that far.
     */
    private class OneThread(
        name: String,
    ) : AutoCloseable {
        private val executor = Executors.newSingleThreadExecutor { Thread(it, name) }
        val dispatcher = executor.asCoroutineDispatcher()

        fun left() {
            executor.submit { }.get()
        }

        override fun close() = executor.shutdown()
    }

    private fun recordedIn(dump: String): String =
        dump
            .lines()
            .first()
            .substringAfter("events, ")
            .substringBefore(" recorded")
}

/** Holds the thread leaving a coroutine until [leave] opens, before the trail records the leaving. */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private class LeaveHeld(
    private val leave: CountDownLatch,
) : AbstractCoroutineContextElement(Key),
    ThreadContextElement<Unit> {
    companion object Key : CoroutineContext.Key<LeaveHeld>

    override fun updateThreadContext(context: CoroutineContext) = Unit

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: Unit,
    ) = leave.await()
}

/** Collections asked for at most while a weak reference is awaited: 5 s. */
private const val GC_TRIES = 250

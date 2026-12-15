package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Poller
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A running loop as [LoopContract] drives it: through its any-thread face only. */
interface LoopUnderTest {
    /** Work made once and handed over as often as the test likes, each time after it ran or was told gone. */
    fun work(
        onLoop: () -> Unit,
        gone: () -> Unit,
    ): HandedWork

    /** Any thread: the loop's time. */
    fun now(): Nanos

    /** Any thread: [action] runs on the loop once its time reaches [due]. */
    fun arm(
        due: Nanos,
        action: () -> Unit,
    ): Armed

    /** Any thread: the loop stops; returns once it has. A second stop does nothing. */
    fun stop()
}

/** Work [LoopUnderTest.work] made. */
fun interface HandedWork {
    /** Any thread: runs it on the loop, or tells it the loop stopped. */
    fun hand()
}

/** A deadline [LoopUnderTest.arm] armed. */
fun interface Armed {
    /** Any thread: true when it was prevented and will never run; false when it had already run, or was past preventing. */
    fun disarm(): Boolean
}

/** What a loop declares beyond the rules every loop keeps. */
sealed interface LoopCapability {
    /** The loop blocks in the poller it is given, so the suite can count and hold its waits. */
    data object TakesAnyPoller : LoopCapability

    /** [LoopUnderTest.stop] stops it, and it frees its poller as it does. */
    data object Stops : LoopCapability
}

/**
 * The contract of a running loop: its driver, port and poller together, seen from other threads. A subclass gives the
 * poller to block in and a running loop over the poller it is handed (a [ProbePoller] around the first); every rule runs
 * against it. A rule its [capabilities] exclude is reported `NOT VERIFIED`, never passed.
 *
 * The rules: handed work runs on one thread that is not the caller's, once, in each caller's order; a hand-over to a
 * sleeping loop wakes it, including one forced into the window between the loop's decision to block and its wait; work
 * handed over while the loop is awake, or by the loop itself, costs no wake; a deadline runs on the loop, never early, in
 * due order, and a disarmed one never; an earlier deadline wakes a loop asleep towards a later one; across a stop each
 * hand-over runs or is told gone exactly once; a stop frees the poller once; a pass that runs one hand-over allocates
 * nothing on the loop where counted.
 */
abstract class LoopContract {
    /** The poller the loop blocks in; the suite wraps it in a [ProbePoller]. */
    abstract fun poller(): Poller

    /** A running loop that blocks in [poller]. */
    abstract fun loop(poller: Poller): LoopUnderTest

    open val capabilities: Set<LoopCapability> = setOf(LoopCapability.TakesAnyPoller, LoopCapability.Stops)

    /** Bytes the loop's thread may allocate for a pass that runs one hand-over and sleeps again. */
    open val passAllocationBudget: Long = 0L

    private val name: String get() = this::class.simpleName ?: "LoopContract"

    private class Rig(
        val probe: ProbePoller,
        val loop: LoopUnderTest,
    )

    private fun rig(body: Rig.() -> Unit) {
        val probe = ProbePoller(poller())
        val rig = Rig(probe, loop(probe))
        try {
            rig.body()
        } finally {
            probe.release()
            rig.loop.stop()
        }
    }

    private fun needs(
        rule: String,
        capability: LoopCapability,
    ): Boolean = (capability in capabilities).also { if (!it) notVerified(name, rule, capability.toString()) }

    /** Runs [body] on the loop and waits for it. */
    private fun LoopUnderTest.onLoop(body: () -> Unit) {
        val done = AtomicInt(0)
        work({
            body()
            done.store(1)
        }, { done.store(2) }).hand()
        waitUntil("work handed to the loop ran") { done.load() != 0 }
        assertEquals(1, done.load(), "the loop ran the work instead of calling it gone")
    }

    /** A no-op hand-over, handed again only once the last one ran. */
    private class Nudge(
        loop: LoopUnderTest,
    ) {
        private val ran = AtomicInt(1)
        private val work = loop.work({ ran.store(1) }, { ran.store(1) })

        fun hand() {
            if (ran.compareAndSet(1, 0)) work.hand()
        }
    }

    private fun LoopUnderTest.loopThread(): Long {
        val key = AtomicLong(0L)
        onLoop { key.store(currentThreadKey()) }
        return key.load()
    }

    @Test
    @JupiterTest
    fun handedWorkRunsOnceOnTheLoopsThreadInTheOrderHanded() =
        rig {
            val loopThread = loop.loopThread()
            assertNotEquals(currentThreadKey(), loopThread, "the loop runs on a thread of its own")
            val order = IntArray(ITEMS)
            val ran = AtomicInt(0)
            val elsewhere = AtomicInt(0)
            val works =
                List(ITEMS) { i ->
                    loop.work({
                        if (currentThreadKey() != loopThread) elsewhere.incrementAndFetch()
                        order[ran.load()] = i
                        ran.incrementAndFetch()
                    }, {})
                }
            works.forEach(HandedWork::hand)
            waitUntil("all $ITEMS ran") { ran.load() == ITEMS }
            assertEquals(0, elsewhere.load(), "work ran off the loop's thread")
            assertEquals((0 until ITEMS).toList(), order.toList(), "work ran out of the order handed")
        }

    @Test
    @JupiterTest
    fun workFromManyThreadsAllRunsAndEachThreadsOrderHolds() =
        rig {
            val last = IntArray(POSTERS) { -1 }
            val outOfOrder = AtomicInt(0)
            val ran = AtomicInt(0)
            repeat(POSTERS) { poster ->
                val works =
                    List(PER_POSTER) { i ->
                        loop.work({
                            if (last[poster] != i - 1) outOfOrder.incrementAndFetch()
                            last[poster] = i
                            ran.incrementAndFetch()
                        }, {})
                    }
                startThread("loop-contract-poster-$poster") { works.forEach(HandedWork::hand) }
            }
            waitUntil("all ${POSTERS * PER_POSTER} ran") { ran.load() == POSTERS * PER_POSTER }
            assertEquals(0, outOfOrder.load(), "a thread's hand-overs ran out of its order")
        }

    @Test
    @JupiterTest
    fun aHandOverToASleepingLoopWakesIt() =
        rig {
            repeat(SLEEPS) { round ->
                // A pause of 0 to 3 ms: the loop is anywhere from mid-pass to asleep when the work lands.
                pauseMillis((round % 4).toLong())
                loop.onLoop { }
            }
        }

    @Test
    @JupiterTest
    fun aHandOverBetweenTheDecisionToSleepAndTheWaitIsNotLost() =
        rig {
            if (!needs("aHandOverBetweenTheDecisionToSleepAndTheWaitIsNotLost", LoopCapability.TakesAnyPoller)) return@rig
            val nudge = Nudge(loop)
            repeat(FORCED) {
                probe.holdNextWait()
                // A loop already asleep waits on: a hand-over brings it round to the wait the gate holds. Not awaited: the
                // loop may stop at the gate before it runs it.
                nudge.hand()
                waitUntil("the loop reached its wait") { probe.holding }
                val ran = AtomicInt(0)
                loop.work({ ran.store(1) }, {}).hand()
                probe.release()
                waitUntil("work handed over while the loop stood at its wait ran") { ran.load() == 1 }
            }
        }

    @Test
    @JupiterTest
    fun anEarlierDeadlineArmedBetweenTheDecisionToSleepAndTheWaitIsNotLost() =
        rig {
            if (!needs("anEarlierDeadlineArmedBetweenTheDecisionToSleepAndTheWaitIsNotLost", LoopCapability.TakesAnyPoller)) return@rig
            loop.arm(loop.now() + LONG_NANOS) {}
            val nudge = Nudge(loop)
            repeat(FORCED) {
                probe.holdNextWait()
                // A loop already asleep waits on: a hand-over brings it round to the wait the gate holds. Not awaited: the
                // loop may stop at the gate before it runs it.
                nudge.hand()
                waitUntil("the loop reached its wait") { probe.holding }
                val fired = AtomicInt(0)
                loop.arm(loop.now() + SHORT_NANOS) { fired.store(1) }
                probe.release()
                waitUntil("a deadline armed while the loop stood at its wait fired") { fired.load() == 1 }
            }
        }

    @Test
    @JupiterTest
    fun workHandedOverWhileTheLoopIsAwakeCostsNoWake() =
        rig {
            if (!needs("workHandedOverWhileTheLoopIsAwakeCostsNoWake", LoopCapability.TakesAnyPoller)) return@rig
            val hold = AtomicInt(HELD)
            val holding = AtomicInt(0)
            loop
                .work({
                    holding.store(1)
                    while (hold.load() == HELD) pauseMillis(1)
                }, {})
                .hand()
            waitUntil("the loop is busy") { holding.load() == 1 }
            val wakesBefore = probe.wakes
            val ran = AtomicInt(0)
            List(ITEMS) { loop.work({ ran.incrementAndFetch() }, {}) }.forEach(HandedWork::hand)
            assertEquals(wakesBefore, probe.wakes, "work handed to a loop busy in a pass woke its poller")
            hold.store(FREE)
            waitUntil("all $ITEMS ran") { ran.load() == ITEMS }
        }

    @Test
    @JupiterTest
    fun workTheLoopHandsItselfCostsNoWake() =
        rig {
            if (!needs("workTheLoopHandsItselfCostsNoWake", LoopCapability.TakesAnyPoller)) return@rig
            val ran = AtomicInt(0)
            val works = List(ITEMS) { loop.work({ ran.incrementAndFetch() }, {}) }
            val wakes = AtomicInt(-1)
            loop.onLoop {
                val before = probe.wakes
                works.forEach(HandedWork::hand)
                wakes.store(probe.wakes - before)
            }
            assertEquals(0, wakes.load(), "the loop's own hand-overs woke its poller")
            waitUntil("all $ITEMS ran") { ran.load() == ITEMS }
        }

    @Test
    @JupiterTest
    fun aDeadlineRunsOnTheLoopAndNeverBeforeItsTime() =
        rig {
            val loopThread = loop.loopThread()
            val firedAt = AtomicLong(0L)
            val firedOn = AtomicLong(0L)
            val due = loop.now() + DUE_NANOS
            loop.arm(due) {
                firedAt.store(loop.now().value)
                firedOn.store(currentThreadKey())
            }
            waitUntil("the deadline fired") { firedAt.load() != 0L }
            assertTrue(firedAt.load() >= due.value, "fired ${(due.value - firedAt.load()) / 1_000} us early")
            assertEquals(loopThread, firedOn.load(), "the deadline ran off the loop's thread")
        }

    @Test
    @JupiterTest
    fun deadlinesRunInTheOrderTheyFallDue() =
        rig {
            val order = IntArray(3)
            val fired = AtomicInt(0)
            val base = loop.now()
            for ((index, offset) in listOf(3, 1, 2).withIndex()) {
                loop.arm(base + offset * DUE_NANOS) {
                    order[fired.load()] = index
                    fired.incrementAndFetch()
                }
            }
            waitUntil("three deadlines fired") { fired.load() == 3 }
            assertEquals(listOf(1, 2, 0), order.toList(), "deadlines ran out of due order")
        }

    @Test
    @JupiterTest
    fun aDisarmedDeadlineNeverRuns() =
        rig {
            // A caller descheduled for longer than DUE_NANOS between arm and disarm finds the deadline already run, and
            // disarm says so; only an answer of "prevented" promises it never runs. So the rule is held to that answer,
            // and attempted until one is prevented.
            var prevented = false
            var attempts = 0
            while (!prevented && attempts < DISARM_ATTEMPTS) {
                attempts++
                val fired = AtomicInt(0)
                prevented = loop.arm(loop.now() + DUE_NANOS) { fired.store(1) }.disarm()
                val later = AtomicInt(0)
                loop.arm(loop.now() + 3 * DUE_NANOS) { later.store(1) }
                waitUntil("a later deadline fired") { later.load() == 1 }
                if (prevented) assertEquals(0, fired.load(), "a deadline disarm prevented ran")
            }
            assertTrue(prevented, "no disarm in $DISARM_ATTEMPTS attempts came before its deadline was due")
        }

    @Test
    @JupiterTest
    fun aDeadlineDisarmedAfterItRanSaysItWasTooLate() =
        rig {
            val fired = AtomicInt(0)
            val armed = loop.arm(loop.now() + DUE_NANOS) { fired.store(1) }
            waitUntil("the deadline fired") { fired.load() == 1 }
            assertEquals(false, armed.disarm(), "a disarm after the deadline ran said it prevented it")
        }

    @Test
    @JupiterTest
    fun anEarlierDeadlineWakesALoopAsleepTowardsALaterOne() =
        rig {
            loop.arm(loop.now() + LONG_NANOS) {}
            pauseMillis(SETTLE_MILLIS)
            val fired = AtomicInt(0)
            val armedAt = loop.now()
            loop.arm(armedAt + DUE_NANOS) { fired.store(1) }
            waitUntil("the earlier deadline fired", millis = LONG_NANOS / NANOS_PER_MILLI / 2) { fired.load() == 1 }
        }

    @Test
    @JupiterTest
    fun acrossAStopEachHandOverRunsOrIsToldGoneExactlyOnce() =
        rig {
            if (!needs("acrossAStopEachHandOverRunsOrIsToldGoneExactlyOnce", LoopCapability.Stops)) return@rig
            val outcomes = Array(ITEMS) { AtomicInt(0) }
            val works = List(ITEMS) { i -> loop.work({ outcomes[i].incrementAndFetch() }, { outcomes[i].incrementAndFetch() }) }
            val handed = AtomicInt(0)
            startThread("loop-contract-stop-poster") {
                works.forEach {
                    it.hand()
                    handed.incrementAndFetch()
                }
            }
            waitUntil("hand-overs began") { handed.load() > 0 }
            loop.stop()
            waitUntil("every hand-over was made") { handed.load() == ITEMS }
            waitUntil("every hand-over ran or was told gone") { outcomes.all { it.load() != 0 } }
            val twice = outcomes.indices.filter { outcomes[it].load() != 1 }
            assertEquals(emptyList(), twice, "hand-overs answered more than once")
            val after = AtomicInt(0)
            loop.work({ after.store(1) }, { after.store(2) }).hand()
            waitUntil("a hand-over after the stop was answered") { after.load() != 0 }
            assertEquals(2, after.load(), "a stopped loop ran work instead of calling it gone")
        }

    @Test
    @JupiterTest
    fun aStopFreesThePollerOnceAndASecondStopDoesNothing() =
        rig {
            if (!needs("aStopFreesThePollerOnceAndASecondStopDoesNothing", LoopCapability.Stops)) return@rig
            if (!needs("aStopFreesThePollerOnceAndASecondStopDoesNothing", LoopCapability.TakesAnyPoller)) return@rig
            loop.onLoop { }
            loop.stop()
            assertEquals(1, probe.closes, "the stop freed the poller")
            loop.stop()
            assertEquals(1, probe.closes, "a second stop freed it again")
        }

    @Test
    @JupiterTest
    fun aPassThatRunsOneHandOverAllocatesNothingOnTheLoop() =
        rig {
            val loopThread = loop.loopThread()
            val counted = allocatedBytes(loopThread)
            if (counted !is Allocated.Counted) {
                return@rig notVerified(name, "aPassThatRunsOneHandOverAllocatesNothingOnTheLoop", "a counting runtime")
            }
            val done = AtomicInt(0)
            val work = loop.work({ done.incrementAndFetch() }, {})

            fun round() {
                repeat(HAND_OVERS) {
                    val before = done.load()
                    work.hand()
                    while (done.load() == before) pauseMillis(0)
                }
            }
            repeat(WARM_UP) { round() }
            val bytes =
                LongArray(ROUNDS) {
                    val before = counted.bytes.read()
                    round()
                    counted.bytes.read() - before
                }
            // The least of the rounds: a JIT compile request charges the thread that asked for it once.
            assertTrue(bytes.min() <= passAllocationBudget, "loop-thread bytes per $HAND_OVERS hand-overs, by round: ${bytes.toList()}")
        }

    private companion object {
        const val ITEMS = 2_000
        const val POSTERS = 4
        const val PER_POSTER = 500
        const val SLEEPS = 200
        const val FORCED = 20
        const val HELD = 0
        const val FREE = 1
        const val DUE_NANOS = 20_000_000L
        const val DISARM_ATTEMPTS = 50
        const val SHORT_NANOS = 1_000_000L
        const val LONG_NANOS = 10_000_000_000L
        const val SETTLE_MILLIS = 50L
        const val WARM_UP = 10
        const val ROUNDS = 8
        const val HAND_OVERS = 256
    }
}

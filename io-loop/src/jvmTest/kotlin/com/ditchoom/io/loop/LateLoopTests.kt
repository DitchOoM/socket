package com.ditchoom.io.loop

import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopWaitedOn
import java.nio.channels.Pipe
import java.nio.channels.SelectionKey
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A loop that falls behind says so, once, with how late and what it was doing, on its own clock. The loop's thread is held on a
 * latch the test controls while the loop's clock is moved on by the test, so how late it was is exact and nothing depends on how
 * fast the machine runs.
 */
class LateLoopTests {
    private val reports = ConcurrentLinkedQueue<LateLoop>()
    private var before = com.ditchoom.io.LateLoopSink.None
    private val pipes = ArrayList<Pipe>()

    @BeforeTest
    fun listen() {
        before = LateLoops.listen { reports += it }
    }

    /** What loop [name] reported: other loops of the process (an earlier test's, still running) report under their own names. */
    private fun from(name: String) = reports.filter { it.loop == name }

    @AfterTest
    fun stopListening() {
        LateLoops.listen(before)
        for (p in pipes) {
            p.source().close()
            p.sink().close()
        }
    }

    private fun holdTheLoop(
        loop: ChannelLoop,
        release: CountDownLatch,
    ) {
        val inside = CountDownLatch(1)
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    inside.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }

                override fun gone(end: LoopStopped) = Unit
            },
        )
        assertTrue(inside.await(10, TimeUnit.SECONDS), "the loop never ran the task")
    }

    @Test
    fun aDeadlineThatRunsSecondsAfterItsTimeIsToldOnceToEverySeatAndToTheListener() {
        val offset = AtomicLong()
        val clock = LoopClock { System.nanoTime() + offset.get() }
        val loop = ChannelLoop("late-loop-a", clock, 1.seconds.inWholeNanoseconds).also { it.start() }
        val pipe = Pipe.open().also { it.source().configureBlocking(false) }.also { pipes += it }
        val told = ArrayBlockingQueue<LateLoop>(4)
        val attached = CountDownLatch(1)
        loop.submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    loop.attach(
                        pipe.source(),
                        SelectionKey.OP_READ,
                        object : ChannelSeat {
                            override fun ready(ops: Int) = Unit

                            override fun loopStopped(end: LoopStopped) = Unit

                            override fun loopLate(report: LateLoop) = told.put(report)
                        },
                    )
                    attached.countDown()
                }

                override fun gone(end: LoopStopped) = Unit
            },
        )
        assertTrue(attached.await(10, TimeUnit.SECONDS))
        val release = CountDownLatch(1)
        holdTheLoop(loop, release)
        // Armed while the loop is held, due a moment after now; two more fall due with it.
        val fired = CountDownLatch(3)
        val due = Nanos(clock.nanos() + 10_000_000L)
        repeat(3) { loop.port.arm(due) { fired.countDown() } }
        // The loop's clock moves on five seconds while its pass is held.
        offset.addAndGet(5.seconds.inWholeNanoseconds)
        release.countDown()
        assertTrue(fired.await(10, TimeUnit.SECONDS), "the deadlines never ran")
        val seen = told.poll(10, TimeUnit.SECONDS)!!
        assertEquals(LoopWaitedOn.Deadline, seen.waitedOn)
        assertEquals("late-loop-a", seen.loop)
        assertTrue(seen.late > 4.seconds && seen.late < 6.seconds, "late by ${seen.late}")
        assertTrue(seen.passes > 0, "the pass count is told")
        assertEquals(null, told.poll(100, TimeUnit.MILLISECONDS), "three late deadlines of one pass are one report to a seat")
        val deadlineReports = from("late-loop-a").filter { it.waitedOn == LoopWaitedOn.Deadline }
        assertEquals(1, deadlineReports.size, "the listener hears one stall once: $reports")
        // The task that held the pass is the other half: a pass that ran five seconds.
        val passReports = from("late-loop-a").filter { it.waitedOn == LoopWaitedOn.Pass }
        assertEquals(1, passReports.size, "the held pass is told once: $reports")
        assertTrue(passReports.single().late > 4.seconds)
    }

    @Test
    fun aLoopThatRunsWithinItsBoundTellsNothing() {
        val loop = ChannelLoop("calm-loop", LoopClock.System, 3_600_000_000_000L).also { it.start() }
        val fired = CountDownLatch(3)
        repeat(3) { loop.port.arm(Nanos(loop.clock.nanos() + 1_000_000L * (it + 1))) { fired.countDown() } }
        assertTrue(fired.await(10, TimeUnit.SECONDS))
        assertTrue(from("calm-loop").isEmpty(), "nothing was late: $reports")
    }

    @Test
    fun aRunningLoopIsListedAsAGaugeWhoseHeldPassIsSeenFromAnotherThread() {
        val offset = AtomicLong()
        val clock = LoopClock { System.nanoTime() + offset.get() }
        val loop = ChannelLoop("gauge-loop", clock, 1.seconds.inWholeNanoseconds).also { it.start() }
        val release = CountDownLatch(1)
        holdTheLoop(loop, release)
        offset.addAndGet(7.seconds.inWholeNanoseconds)
        val gauge = LateLoops.running().single { it.name == "gauge-loop" }
        assertTrue(gauge.passRunningFor() > 6.seconds, "the held pass runs for ${gauge.passRunningFor()}")
        assertTrue(gauge.passes() > 0)
        release.countDown()
    }
}

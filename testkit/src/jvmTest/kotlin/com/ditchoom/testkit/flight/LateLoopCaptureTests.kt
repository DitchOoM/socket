@file:OptIn(InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.GaugeTicket
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopGauge
import com.ditchoom.io.LoopWaitedOn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The first late loop of a test takes the thread stacks and the machine's state while the loop is still held, once, and writes
 * them beside the test's flight recording; a test whose loops are never late takes nothing. The loop here is a thread blocked on
 * a latch the test holds, on a clock the test moves: nothing depends on how fast the machine runs.
 */
class LateLoopCaptureTests {
    private val directory = Files.createTempDirectory("late-loop").toFile()
    private val settings = listOf("core.flight.dir", "core.flight.root", "core.flight.lane")
    private val before = settings.associateWith { System.getProperty(it) }

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
        System.setProperty("core.flight.lane", "a-job:a-module:jvmTest")
    }

    @AfterTest
    fun back() {
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        directory.deleteRecursively()
    }

    /** A loop's gauge whose clock the test moves: the pass began at 0 and has run for as long as the test said. */
    private class HeldLoop(
        override val name: String,
    ) : LoopGauge {
        val clock = AtomicLong(0L)
        val running =
            java.util.concurrent.atomic
                .AtomicBoolean(false)

        override fun passRunningFor(): Duration = if (running.get()) clock.get().nanoseconds else Duration.ZERO

        override fun passes(): Long = 7L
    }

    private fun filesOf(test: String): List<File> =
        File(directory, "LateLoopCaptureTests").listFiles { f -> f.name.startsWith("$test.late") }.orEmpty().sortedBy {
            it.name
        }

    /** The capture is awaited as the library's own event; the timeout is the test's hang guard, never a pace. */
    private fun awaitCaptures(
        count: Int,
        from: Int,
    ) {
        runBlocking { withTimeout(HANG_GUARD) { LateLoopCapture.awaitCaptures(from + count) } }
        assertEquals(from + count, LateLoopCapture.captures, "the capture was not taken")
    }

    @Test
    fun theFirstLateLoopOfATestTakesOneCaptureWithTheStuckThreadsStackInIt() {
        val started = LateLoopCapture.captures
        val held = HeldLoop("late-test-loop")
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loop =
            Thread({
                held.running.set(true)
                inside.countDown()
                // The loop's pass does not return: it waits on a latch the test holds.
                release.await(60, TimeUnit.SECONDS)
                held.running.set(false)
            }, "late-test-loop")
        val listed: GaugeTicket = LateLoops.register(held)
        try {
            TestFlights.begin(TestName("LateLoopCaptureTests", "held"))
            loop.start()
            assertTrue(inside.await(10, TimeUnit.SECONDS))
            // Not late yet: the loop's own clock says the pass has run for nothing.
            held.clock.set(0L)
            // The loop's clock moves past the bound while its thread is held.
            held.clock.set(5.seconds.inWholeNanoseconds)
            awaitCaptures(1, started)
            // A second late loop in the same test, and a report from the loop itself, add nothing.
            LateLoopCapture.late(LateLoop("another", 9.seconds, LateLoops.BOUND, LoopWaitedOn.Deadline, 3L))
            LateLoopCapture.late(LateLoop("late-test-loop", 9.seconds, LateLoops.BOUND, LoopWaitedOn.Pass, 3L))
            assertEquals(started + 1, LateLoopCapture.captures, "exactly one capture a test")
            val files = filesOf("held").map { it.name }
            assertTrue("held.late.txt" in files, "summary: $files")
            assertTrue("held.late.threads.txt" in files, "threads: $files")
            val summary = File(directory, "LateLoopCaptureTests/held.late.txt").readText()
            assertTrue("late-test-loop" in summary && "taken at" in summary && "load average" in summary, summary)
            val threads = File(directory, "LateLoopCaptureTests/held.late.threads.txt").readText()
            val block = threads.substringAfter("\"late-test-loop\"").substringBefore("\n\n")
            assertTrue("CountDownLatch" in block || "await" in block, "the stuck thread's stack is not in the capture:\n$block")
            assertTrue(
                threads.indexOf("\"late-test-loop\"") <
                    threads.indexOf("\"main\"").let {
                        if (it <
                            0
                        ) {
                            Int.MAX_VALUE
                        } else {
                            it
                        }
                    },
                "the late thread comes first",
            )
            val os = System.getProperty("os.name").lowercase()
            if ("mac" in os || "linux" in os) {
                assertTrue(File(directory, "LateLoopCaptureTests/held.late.native.txt").exists(), "no native stack on $os: $summary")
            }
        } finally {
            release.countDown()
            loop.join(10_000)
            listed.stopped()
            TestFlights.passed()
        }
    }

    @Test
    fun aLoopThatReportsItselfLateTakesNoStackBecauseItIsBackAndItsStackIsTheReport() {
        val started = LateLoopCapture.captures
        try {
            TestFlights.begin(TestName("LateLoopCaptureTests", "selfreport"))
            val reporter =
                Thread({
                    LateLoopCapture.late(LateLoop("self-reporting-loop", 9.seconds, LateLoops.BOUND, LoopWaitedOn.Deadline, 3L))
                }, "self-reporting-loop")
            reporter.start()
            awaitCaptures(1, started)
            reporter.join(10_000)
            val files = filesOf("selfreport").map { it.name }
            assertEquals(listOf("selfreport.late.txt"), files, "a loop's own report takes no stack: $files")
            val summary = File(directory, "LateLoopCaptureTests/selfreport.late.txt").readText()
            assertTrue("reported itself after its stall had ended" in summary, summary)
        } finally {
            TestFlights.passed()
        }
    }

    @Test
    fun aTestWhoseLoopsAreNeverLateTakesNothing() {
        val started = LateLoopCapture.captures
        val calm = HeldLoop("calm-loop")
        calm.running.set(true)
        // The loop's clock stays inside the bound however long the machine takes: the watch can only see a pass of 900 ms.
        calm.clock.set(900_000_000L)
        val listed = LateLoops.register(calm)
        try {
            TestFlights.begin(TestName("LateLoopCaptureTests", "calm"))
            val looked = lateLoopWatchLooks.value
            // Five looks of the watch, each told by the watch itself; the timeout is the hang guard.
            runBlocking { withTimeout(HANG_GUARD) { lateLoopWatchLooks.first { it >= looked + 5 } } }
            assertEquals(started, LateLoopCapture.captures, "a capture was taken though no loop was late")
            assertTrue(filesOf("calm").isEmpty(), "files were written: ${filesOf("calm").map { it.name }}")
        } finally {
            listed.stopped()
            TestFlights.passed()
        }
    }

    private companion object {
        val HANG_GUARD = 60.seconds
    }
}

package com.ditchoom.testkit.flight

import com.ditchoom.trace.EndedFlight
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.LiveAnswer
import com.ditchoom.trace.LiveFlight
import com.ditchoom.trace.LiveFlights
import com.ditchoom.trace.LiveRead
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** A recorded body that runs past its stall bound has its evidence written while it still runs, once, and is not failed. */
class StallWatchTests {
    private val directory = Files.createTempDirectory(keep, "run-").toFile()

    private companion object {
        /**
         * Under the build's own core-flight directory (the one CI uploads on failure), in a parent cleared once when
         * the class loads: each test gets a fresh subdirectory that survives it, so a failing test's bundle is kept.
         */
        val keep: java.nio.file.Path =
            File(System.getProperty("core.flight.dir") ?: System.getProperty("java.io.tmpdir"), "StallWatchTests-evidence")
                .also {
                    it.deleteRecursively()
                    it.mkdirs()
                }.toPath()
    }

    private val settings = listOf("core.flight.dir", "core.flight.root", "core.flight.lane", "core.flight.stall")
    private val before = settings.associateWith { System.getProperty(it) }

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
        System.setProperty("core.flight.lane", "a-job:a-module:jvmTest")
        System.setProperty("core.flight.stall", "0.3")
        // The manifest exists before the watch's line does, as it does between the append's create and its write, and
        // in any lane where an earlier test already failed: only a whole line says the watch has written.
        File(directory, "manifest.jsonl").createNewFile()
    }

    @AfterTest
    fun back() {
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        // The directory stays: a failing run's bundle is what CI uploads from build/core-flight.
    }

    /** Whether [manifest] holds a whole line: the watch's append ends with its newline, and the file exists before it. */
    private fun hasLine(manifest: File): Boolean = manifest.readText().endsWith("\n")

    /** A connection whose holder answers at once, and one whose holder never does. */
    private class Answering(
        override val side: FlightSide,
        private val read: LiveRead,
    ) : LiveFlight {
        override fun ask(): LiveAnswer = LiveAnswer { read }
    }

    /** On a time source of the test's own: how long the timer waits is what is left of the bound, and nothing is written before it. */
    @Test
    fun theWatchAsksToBeCheckedAgainWhenTheBoundComesAndWritesNothingBefore() {
        val time = TestTimeSource()
        val watch = StallWatcher(time) { TimerStart.Started(NoTimer) }
        val armed = watch.arm(BodyCapture(Throwable("site"), Job(), startResumeTrail(events = 1).also { it.freeze() }))
        assertEquals(300.milliseconds, watch.check())
        time += 299.milliseconds
        assertEquals(1.milliseconds, watch.check())
        assertEquals("", File(directory, "manifest.jsonl").readText(), "nothing is written before the bound")
        watch.disarm(armed)
        time += 1.seconds
        assertEquals(60.seconds, watch.check(), "a body that left is not watched")
        assertEquals("", File(directory, "manifest.jsonl").readText())
    }

    private object NoTimer : StallTimer {
        override fun wake() = Unit
    }

    @Test
    fun aHungBodyLeavesItsEvidenceMarkedStalledWhileItStillRuns() {
        val method = "aHungBodyLeavesItsEvidenceMarkedStalledWhileItStillRuns"
        val manifest = File(directory, "manifest.jsonl")
        recordedBlocking {
            FlightEvidence.add(EndedFlight(FlightSide.Client, listOf(TraceEvent.State(5.milliseconds, "client-closed", null)), "Closed"))
            LiveFlights.register(
                Answering(FlightSide.Server, LiveRead.Answered("Open", listOf(TraceEvent.State(7.milliseconds, "ring", null)))),
            )
            LiveFlights.register(
                Answering(FlightSide.Client, LiveRead.Waiting("Open", listOf(TraceEvent.State(9.milliseconds, "ops", null)))),
            )
            val hung = launch(CoroutineName("hung-handler")) { awaitCancellation() }
            // The body is still running: it waits here for the watch's own thread to write.
            withTimeout(30.seconds) { while (!hasLine(manifest)) delay(10.milliseconds) }

            val line = manifest.readLines().single()
            assertTrue(
                line.startsWith("{\"test\":\"StallWatchTests.$method\",\"lane\":\"a-job:a-module:jvmTest\",\"stalled\":\"+0s\","),
                line,
            )
            val dir = File(directory, "StallWatchTests")
            val jobs = File(dir, "$method.stalled.jobs.txt").readText()
            assertTrue(jobs.startsWith("stalled at +0 s: the test body was still running"), jobs)
            assertTrue("hung-handler StandaloneCoroutine Active" in jobs, jobs)
            assertTrue(File(dir, "$method.stalled.resumes.txt").readText().startsWith("stalled at +"))
            assertTrue("\"core-flight-stall-watch\"" in File(dir, "$method.stalled.threads.txt").readText())
            assertTrue("client-closed" in File(dir, "$method.stalled.client-0.trace").readText())
            assertTrue("ring" in File(dir, "$method.stalled.live-server-0.trace").readText())
            assertTrue("ops" in File(dir, "$method.stalled.live-client-1.trace").readText())
            for (name in listOf("jobs.txt", "resumes.txt", "threads.txt", "client-0.trace", "live-server-0.trace", "live-client-1.trace")) {
                assertTrue("\"StallWatchTests/$method.stalled.$name\"" in line, "the manifest lists $name: $line")
            }

            // Once per body: the watch is given its next checks, with the body long past its bound, and writes nothing more.
            repeat(3) { StallWatch.check() }
            assertEquals(1, manifest.readLines().size)
            hung.cancel()
        }
        // A body that went on to pass writes nothing more, and keeps nothing.
        assertEquals(1, manifest.readLines().size)
        assertEquals(emptyList(), FlightEvidence.release())
        assertEquals(emptyList(), LiveFlights.running())
    }

    @Test
    fun aBodyThatReturnedWhileItsChildHangsIsStillWatchedUntilItsScopeEnds() {
        val manifest = File(directory, "manifest.jsonl")
        recordedBlocking {
            val hung = launch(CoroutineName("hung-after-return")) { awaitCancellation() }
            // The body returns at once: runBlocking then waits for both children, and the watch must still be on.
            launch {
                val seen = withTimeoutOrNull(30.seconds) { while (!hasLine(manifest)) delay(10.milliseconds) }
                hung.cancel()
                // A timeout's own exception is a cancellation, which would end this child quietly: fail by name instead.
                if (seen == null) fail("no stalled evidence while runBlocking waited for its children")
            }
        }
        val line = manifest.readLines().single()
        assertTrue("\"stalled\":\"+0s\"" in line, line)
        val jobs =
            File(
                directory,
                "StallWatchTests/aBodyThatReturnedWhileItsChildHangsIsStillWatchedUntilItsScopeEnds.stalled.jobs.txt",
            ).readText()
        assertTrue("hung-after-return StandaloneCoroutine Active" in jobs, jobs)
    }
}

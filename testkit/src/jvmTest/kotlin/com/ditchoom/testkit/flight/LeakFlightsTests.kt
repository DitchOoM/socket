package com.ditchoom.testkit.flight

import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.ParkedFlights
import com.ditchoom.transport.trace.TraceEvent
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The leak kit settles a test after its body ended, so by then a passing test's flight recordings were deleted. A test the kit
 * names as a LEAK or HELD keeps them, copied beside the kit's report; every other test's go when the next test begins, whatever
 * the order in which the runner's pass and the kit's verdict arrive.
 */
class LeakFlightsTests {
    private val directory = Files.createTempDirectory("leakflights").toFile()
    private val report = File(directory, "leakkit")
    private val leaks = LeakFlights(report)

    @BeforeTest
    fun start() = FlightEvidence.release().let { }

    @AfterTest
    fun back() {
        FlightEvidence.release()
        directory.deleteRecursively()
    }

    /** A test whose body made [connections] connections that ended, then passed: what the runner parks. */
    private fun passedWith(
        method: String,
        connections: Int,
    ): ParkedFlights {
        FlightEvidence.keep()
        FlightEvidence.spillTo(JvmFlightSpill("$directory/core-flight/LeakCase", method))
        repeat(connections) {
            FlightEvidence.addEnded(FlightSide.Client, "Closed", false) {
                it.emit(TraceEvent.State(5.milliseconds, "connection $it of $method", null))
            }
        }
        return TestFlights.passedKeeping()
    }

    /** The files still there once the spill writer, which deletes in the background, has caught up. */
    private fun original(method: String): List<File> {
        JvmFlightSpill("$directory/core-flight/LeakCase", method).flush()
        return File(directory, "core-flight/LeakCase").listFiles { f -> f.name.startsWith(method) }.orEmpty().toList()
    }

    private fun kept(method: String) =
        File(report, "flights/LeakCase.$method")
            .listFiles()
            .orEmpty()
            .map { it.name }
            .sorted()

    @Test
    fun aTestTheKitNamesAfterItPassedKeepsItsRecordingsBesideTheReport() {
        leaks.begin()
        val parked = passedWith("named", 2)
        leaks.passed(TestName("LeakCase", "named"), parked)
        assertEquals(2, original("named").size, "the files outlive the test's end: the kit has not spoken yet")
        leaks.named(TestName("LeakCase", "named"), "LEAK named: quic#1 (ended): 5 out")
        assertEquals(listOf("client-0.trace", "client-1.trace", "leak.txt"), kept("named"))
        assertTrue(File(report, "flights/LeakCase.named/leak.txt").readText().contains("quic#1"), "the finding is beside the files")
        assertTrue(File(report, "flights/LeakCase.named/client-0.trace").readText().contains("connection"), "a recording is kept whole")
        assertEquals(0, original("named").size, "the originals are not kept twice")
    }

    @Test
    fun aTestThatWasDiscardedAsPassedHasNothingLeftForTheKitToName() {
        // What the runner did before: passed() deletes the files when the body ended, and the kit speaks up to a minute later.
        FlightEvidence.keep()
        FlightEvidence.spillTo(JvmFlightSpill("$directory/core-flight/LeakCase", "discarded"))
        FlightEvidence.addEnded(FlightSide.Client, "Closed", false) { it.emit(TraceEvent.State(5.milliseconds, "x", null)) }
        TestFlights.passed()
        leaks.begin()
        leaks.named(TestName("LeakCase", "discarded"), "LEAK discarded: quic#9")
        assertEquals(emptyList(), original("discarded"), "the files went with the pass")
        assertFalse(
            File(report, "flights/LeakCase.discarded").listFiles().orEmpty().any { it.name.endsWith(".trace") },
            "no recording to keep",
        )
    }

    @Test
    fun aVerdictThatArrivesBeforeTheRunnersPassStillKeepsThem() {
        leaks.begin()
        leaks.named(TestName("LeakCase", "early"), "HELD early: quic#2: 1 out")
        assertFalse(File(report, "flights").exists(), "nothing to copy yet")
        leaks.passed(TestName("LeakCase", "early"), passedWith("early", 1))
        assertEquals(listOf("client-0.trace", "leak.txt"), kept("early"))
    }

    @Test
    fun aTestTheKitDidNotNameHasItsRecordingsDeletedWhenTheNextTestBegins() {
        leaks.begin()
        leaks.passed(TestName("LeakCase", "clean"), passedWith("clean", 3))
        assertEquals(3, original("clean").size)
        leaks.begin()
        assertEquals(0, original("clean").size, "dropped at the next test's start")
        assertFalse(File(report, "flights").exists(), "nothing was copied for a clean test")
    }

    @Test
    fun aLaterFindingOfTheSameTestAddsToTheSameFile() {
        leaks.begin()
        leaks.passed(TestName("LeakCase", "two"), passedWith("two", 1))
        leaks.named(TestName("LeakCase", "two"), "LEAK two: quic#3")
        leaks.named(TestName("LeakCase", "two"), "HELD two: quic#4")
        val text = File(report, "flights/LeakCase.two/leak.txt").readText()
        assertTrue(text.contains("quic#3") && text.contains("quic#4"), text)
    }
}

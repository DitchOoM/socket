package com.ditchoom.testkit.flight

import com.ditchoom.trace.EndedFlight
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.FlightsDropped
import com.ditchoom.trace.SpilledFlight
import com.ditchoom.trace.TraceEvent
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a test keeps of its ended connections' recordings is bounded in bytes whatever the number of connections: written to
 * files as they end where there are files, only an index in memory, and the same limit on memory where there are none. The
 * oldest of the ordinary ends go first; the newest and any that ended in an error stay; how many went is written in the bundle.
 */
class FlightSpillTests {
    private val directory = Files.createTempDirectory("spill").toFile()
    private val settings = listOf("core.flight.dir", "core.flight.root", "core.flight.lane", "core.flight.spill", "core.flight.limit.bytes")
    private val before = settings.associateWith { System.getProperty(it) }

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
        System.setProperty("core.flight.lane", "a-job:a-module:jvmTest")
        FlightEvidence.release()
    }

    @AfterTest
    fun back() {
        FlightEvidence.release()
        FlightEvidence.limitBytes(FlightEvidence.DEFAULT_LIMIT_BYTES)
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        directory.deleteRecursively()
    }

    /** One recording of about [HEX] characters, so the number of recordings the limit holds is known. */
    private fun end(
        errored: Boolean = false,
        side: FlightSide = FlightSide.Client,
        name: String = "Closed",
    ) = FlightEvidence.addEnded(side, name, errored) {
        it.emit(TraceEvent.State(5.milliseconds, "x".repeat(HEX), null))
    }

    /** The size of one recording [end] makes, measured. */
    private fun unitBytes(): Long {
        FlightEvidence.keep()
        FlightEvidence.spillTo(JvmFlightSpill("$directory/SpillTest", "probe"))
        end()
        val size =
            FlightEvidence
                .release()
                .filterIsInstance<SpilledFlight>()
                .single()
                .bytes
        filesOf("probe").forEach { it.delete() }
        return size
    }

    private fun filesOf(method: String) =
        File(directory, "SpillTest").listFiles { f -> f.name.startsWith(method) }.orEmpty().sortedBy {
            it.name
        }

    /**
     * Ends handed over by many threads at once all reach disk once the writer is flushed, and the hand-over never parks a calling
     * thread: it takes no lock, so a loop that ends a thousand connections together is not read as blocking by the loop guard.
     */
    @Test
    fun endsHandedOverByManyThreadsAtOnceAllReachDiskWithoutAnyThreadParking() {
        val spill = JvmFlightSpill("$directory/SpillTest", "herd")
        val threads = 8
        val each = 200
        val start = java.util.concurrent.CountDownLatch(1)
        val parked =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        val workers =
            List(threads) { t ->
                Thread {
                    start.await()
                    repeat(each) { i ->
                        spill.write((t * each + i).toLong(), FlightSide.Client, "x", false)
                        if (Thread.currentThread().state == Thread.State.WAITING) parked.incrementAndGet()
                    }
                }.also { it.start() }
            }
        start.countDown()
        workers.forEach { it.join() }
        spill.flush()
        assertEquals(threads * each, filesOf("herd").size)
        assertEquals(0, parked.get())
    }

    @Test
    fun manyEndsStayUnderTheLimitInMemoryAndOnDiskAndTheDropsAreCounted() {
        val unit = unitBytes()
        FlightEvidence.limitBytes(10 * unit)
        FlightEvidence.keep()
        FlightEvidence.spillTo(JvmFlightSpill("$directory/SpillTest", "many"))
        // 200 ordinary ends, two of them ended in an error among the oldest, and the newest at the end.
        end(errored = true, name = "error-first")
        repeat(100) { end() }
        end(errored = true, name = "error-middle")
        repeat(100) { end() }
        val kept = FlightEvidence.release()
        val files = kept.filterIsInstance<SpilledFlight>()
        val dropped = kept.filterIsInstance<FlightsDropped>().single()
        assertTrue(kept.none { it is EndedFlight }, "no recording is held as events in memory")
        assertEquals(202, files.size + dropped.count.toInt(), "every end is kept or counted dropped")
        assertTrue(
            files.sumOf { it.bytes } <= 10 * unit + 2 * unit,
            "kept bytes ${files.sumOf { it.bytes }} are within the limit and the errors",
        )
        assertEquals(listOf("error-first", "error-middle"), files.filter { it.errored }.map { it.end }, "every error stays")
        assertEquals(files.size, filesOf("many").size, "files left are exactly the ones kept: ${filesOf("many").map { it.name }}")
        // File.path spells every separator the host's way; the spill's own path joins with a slash, which Windows keeps as it was given.
        assertEquals(files.map { File(it.path.text).path }.sorted(), filesOf("many").map { it.path }.sorted())
        assertEquals("client-${files.maxOf { it.label.substringAfter('-').toLong() }}", files.last().label, "the newest end stays")
        assertTrue(File(files.first().path.text).readText().contains("xxxx"), "a file holds the recording")
    }

    @Test
    fun aPassingTestDeletesItsFiles() {
        FlightEvidence.keep()
        FlightEvidence.spillTo(JvmFlightSpill("$directory/SpillTest", "passing"))
        repeat(20) { end() }
        val spill = JvmFlightSpill("$directory/SpillTest", "passing")
        spill.flush()
        assertEquals(20, filesOf("passing").size)
        FlightEvidence.discard()
        spill.flush()
        assertEquals(emptyList(), filesOf("passing").map { it.name }, "nothing is left of a test that passed")
    }

    @Test
    fun withoutFilesTheSameLimitHoldsInMemory() {
        val unit = unitBytes()
        FlightEvidence.limitBytes(10 * unit)
        FlightEvidence.keep()
        repeat(100) { end() }
        end(errored = true, name = "error-last-but-one")
        end()
        val kept = FlightEvidence.release()
        val flights = kept.filterIsInstance<EndedFlight>()
        val dropped = kept.filterIsInstance<FlightsDropped>().single()
        assertEquals(102, flights.size + dropped.count.toInt())
        assertTrue(flights.size in 2..12, "${flights.size} kept")
        assertTrue(flights.any { it.end == "error-last-but-one" })
        assertEquals("Closed", flights.last().end, "the newest stays")
    }

    @Test
    fun aFailedTestsBundleStillHasEveryConnectionItEnded() {
        val method = "aFailedTestsBundleStillHasEveryConnectionItEnded"
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    end(side = FlightSide.Client, name = "client-closed")
                    end(side = FlightSide.Server, name = "server-closed")
                    throw IllegalStateException("planted")
                }
            }
        val written = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }
        val traces = written.filter { it.endsWith(".trace") }
        assertEquals(2, traces.size, written.toString())
        assertTrue(traces[0].contains("$method.client-"), traces[0])
        assertTrue(traces[1].contains("$method.server-"), traces[1])
        assertTrue(File(traces[0]).readText().contains("xxxx"))
        for (path in written) assertTrue(File(path).exists(), "$path exists")
        assertTrue("client-closed" in failure.message.orEmpty() && "server-closed" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun theBundleSaysHowManyWereDropped() {
        val method = "theBundleSaysHowManyWereDropped"
        System.setProperty("core.flight.limit.bytes", (3 * unitBytes()).toString())
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    repeat(50) { end() }
                    throw IllegalStateException("planted")
                }
            }
        val written = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }
        val dropped = written.single { it.endsWith("$method.flights-dropped.txt") }
        val count = File(dropped).readText().substringBefore(' ').toInt()
        val kept = written.count { it.endsWith(".trace") }
        assertTrue(kept in 1..5, "kept $kept")
        assertEquals(50, count + kept, File(dropped).readText())
    }

    private companion object {
        const val HEX = 400
    }
}

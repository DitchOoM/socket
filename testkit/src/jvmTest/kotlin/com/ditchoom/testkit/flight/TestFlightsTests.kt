package com.ditchoom.testkit.flight

import com.ditchoom.address.IpFamily
import com.ditchoom.buffer.bytes
import com.ditchoom.trace.EndedFlight
import com.ditchoom.trace.EndedLoop
import com.ditchoom.trace.FlightEvidence
import com.ditchoom.trace.FlightSide
import com.ditchoom.trace.HandOffReport
import com.ditchoom.trace.HandOffTag
import com.ditchoom.trace.LoopStop
import com.ditchoom.trace.LoopTally
import com.ditchoom.trace.Recording
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.AssumptionViolatedException
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds

/** A recorded body: kept while it runs, written and named only when the outermost one fails. */
class TestFlightsTests {
    private val directory = Files.createTempDirectory("flights").toFile()
    private val settings = listOf("core.flight.dir", "core.flight.root", "core.flight.lane", "quic.qlog.dir", "core.capture.heavy")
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

    private val tally = LoopTally(9, 7, 5, 4, 3, 2, 6, 1)

    private fun ended(
        side: FlightSide,
        state: String,
    ) = FlightEvidence.add(EndedFlight(side, listOf(TraceEvent.State(5.milliseconds, state, null)), "Closed"))

    @Test
    fun aFailedBodyWritesEachEndedConnectionAndItsFailureNamesTheFiles() {
        val planted = IllegalStateException("planted")
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    ended(FlightSide.Client, "client-closed")
                    ended(FlightSide.Server, "server-closed")
                    throw planted
                }
            }
        assertSame(planted, failure.cause)
        val files = assertIs<EvidenceWritten.Files>(failure.evidence)
        assertEquals(
            listOf(
                "${directory.path}/TestFlightsTests/aFailedBodyWritesEachEndedConnectionAndItsFailureNamesTheFiles.failure.txt",
                "${directory.path}/TestFlightsTests/aFailedBodyWritesEachEndedConnectionAndItsFailureNamesTheFiles.jobs.txt",
                "${directory.path}/TestFlightsTests/aFailedBodyWritesEachEndedConnectionAndItsFailureNamesTheFiles.client-0.trace",
                "${directory.path}/TestFlightsTests/aFailedBodyWritesEachEndedConnectionAndItsFailureNamesTheFiles.server-1.trace",
            ),
            files.paths.map { it.text },
        )
        for (path in files.paths.map { it.text }) assertTrue(path in failure.message.orEmpty(), "the failure names $path")
        assertTrue(File(files.paths[2].text).readText().contains("client-closed"))
        assertTrue(File(files.paths[3].text).readText().contains("server-closed"))
    }

    /**
     * Every connection's end is named in full in the failure, the file list's cut notwithstanding: the end is kept beside
     * the recording, never only inside a ring that may have wrapped past the close.
     */
    @Test
    fun theFailureNamesEveryConnectionsEndInFullEvenPastTheNamedFiles() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    for (n in 0 until 12) {
                        FlightEvidence.add(
                            EndedFlight(
                                FlightSide.Client,
                                emptyList(),
                                "peer: transport ProtocolViolation (0xa), frame CRYPTO (0x6), reason \"n$n\"",
                            ),
                        )
                    }
                    throw IllegalStateException("planted")
                }
            }
        val message = failure.message.orEmpty()
        assertTrue("connections ended (12):" in message, message)
        for (n in 0 until 12) {
            assertTrue("client-$n: peer: transport ProtocolViolation (0xa), frame CRYPTO (0x6), reason \"n$n\"" in message, message)
        }
    }

    /**
     * A test the lane escalated (its last red named no cause) writes each connection's datagrams for text2pcap beside its
     * recording, and its failure says it ran under the heavy capture; any other test writes none.
     */
    @Test
    fun anEscalatedTestWritesItsDatagramsForAPacketCaptureAndSaysSo() {
        val method = "anEscalatedTestWritesItsDatagramsForAPacketCaptureAndSaysSo"
        System.setProperty("core.capture.heavy", "some.Other.test,com.ditchoom.testkit.flight.TestFlightsTests.$method[jvm]")
        val path =
            com.ditchoom.trace
                .TracePath(IpFamily.V4, 4433, 0L, 0x7f000001L)
        val events =
            listOf(
                TraceEvent.DgramOut(1.milliseconds, 18.bytes, path, "c0000000010102030405060708090a0b0c0d"),
                TraceEvent.DgramIn(2500.milliseconds, 3.bytes, path, "abcdef"),
            )
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    FlightEvidence.add(EndedFlight(FlightSide.Client, events, "peer: application 0x1, no reason"))
                    throw IllegalStateException("planted")
                }
            }
        val dump = File("${directory.path}/TestFlightsTests/$method.client-0.packets.txt")
        // The paths are joined with a slash; File.path spells the separators the host's way.
        assertTrue(
            dump.path in
                assertIs<EvidenceWritten.Files>(failure.evidence)
                    .paths
                    .map {
                        it.text
                    }.map { File(it).path },
            "${failure.evidence}",
        )
        assertEquals(
            listOf(
                "O 00:00:00.001000",
                "000000 c0 00 00 00 01 01 02 03 04 05 06 07 08 09 0a 0b",
                "000010 0c 0d",
                "",
                "I 00:00:02.500000",
                "000000 ab cd ef",
                "",
            ),
            dump.readLines().filterNot { it.startsWith("#") },
        )
        assertTrue("heavy capture: on" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aTestTheLaneDidNotEscalateWritesNoDatagrams() {
        System.setProperty("core.capture.heavy", "some.Other.test")
        val path =
            com.ditchoom.trace
                .TracePath(IpFamily.V4, 4433, 0L, 0x7f000001L)
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    FlightEvidence.add(EndedFlight(FlightSide.Client, listOf(TraceEvent.DgramIn(1.milliseconds, 1.bytes, path, "ab")), "x"))
                    throw IllegalStateException("planted")
                }
            }
        val paths = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }
        assertTrue(paths.none { it.endsWith(".packets.txt") }, "$paths")
        assertTrue("heavy capture" !in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aStoppedLoopIsWrittenWithItsStackNamedInTheFailureAndListedInTheManifest() {
        val thrown = IllegalStateException("thrown by a pass")
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    FlightEvidence.add(EndedLoop("quic-loop-0", LoopStop.PassFailed(thrown), tally, emptyList()))
                    ended(FlightSide.Client, "closed")
                    throw IllegalStateException("planted")
                }
            }
        val method = "aStoppedLoopIsWrittenWithItsStackNamedInTheFailureAndListedInTheManifest"
        val thrownFile = "${directory.path}/TestFlightsTests/$method.failure.txt"
        val jobs = "${directory.path}/TestFlightsTests/$method.jobs.txt"
        val loop = "${directory.path}/TestFlightsTests/$method.quic-loop-0.loop"
        val trace = "${directory.path}/TestFlightsTests/$method.client-0.trace"
        assertEquals(listOf(thrownFile, jobs, loop, trace), assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text })
        val text = File(loop).readText()
        assertTrue(text.startsWith("pass failed\n"), text)
        assertTrue("thrown by a pass" in text && "TestFlightsTests" in text, "the file holds the stack: $text")
        assertTrue(
            "quic-loop-0 stopped: a pass threw $thrown" in failure.message.orEmpty(),
            "the failure names the loop's end: ${failure.message}",
        )
        assertEquals(
            listOf(
                "{\"test\":\"TestFlightsTests.$method\",\"lane\":\"a-job:a-module:jvmTest\"," +
                    "\"files\":[\"TestFlightsTests/$method.failure.txt\",\"TestFlightsTests/$method.jobs.txt\",\"TestFlightsTests/$method.quic-loop-0.loop\",\"TestFlightsTests/$method.client-0.trace\"]}",
            ),
            File(directory, "manifest.jsonl").readLines(),
        )
    }

    /**
     * A loop's file carries what it counted and its own recording, and a datagram refused by a caller's send and handed
     * off by the loop's later is one line of the hand-off report, with its write → hand-off gap.
     */
    @Test
    fun aStoppedLoopsFileCarriesItsCountsAndRecordingAndTheHandOffReportJoinsARefusalToItsHandOff() {
        val refused = TraceEvent.HandOff(36.milliseconds, 286.bytes, "WouldBlock", 120.microseconds, HandOffTag.Known("0123456789abcdef"))
        val handed = TraceEvent.HandOff(174.milliseconds, 286.bytes, "Sent", 138.milliseconds, HandOffTag.Known("0123456789abcdef"))
        val prompt = TraceEvent.HandOff(40.milliseconds, 39.bytes, "Sent", 15.microseconds, HandOffTag.Known("fedcba9876543210"))
        val wake = TraceEvent.Wake(174.milliseconds, "Writable", 137.milliseconds)
        val gate = TraceEvent.SendGate(36.milliseconds, "Full", 1)
        assertFailsWith<RecordedFailure> {
            recordedBlocking {
                FlightEvidence.add(EndedLoop("quic-loop-0", LoopStop.Closed, tally, listOf(gate, wake, handed, prompt)))
                FlightEvidence.add(EndedFlight(FlightSide.Server, listOf(refused), "Closed"))
                throw IllegalStateException("planted")
            }
        }
        val method = "aStoppedLoopsFileCarriesItsCountsAndRecordingAndTheHandOffReportJoinsARefusalToItsHandOff"
        val loop = File("${directory.path}/TestFlightsTests/$method.quic-loop-0.loop").readLines()
        assertEquals(
            listOf(
                "closed",
                "counts passes=9 waits=7 received=5 sent=4 refused=3 receiveFailures=2 truncated=6 lanesCut=1 startedAfterNanos=0 longestPassNanos=0",
                gate.toString(),
                wake.toString(),
                handed.toString(),
                prompt.toString(),
            ),
            loop,
        )
        assertEquals(
            listOf(
                "hand-offs: 2 datagrams, 1 refused before the socket took them, longest write→hand-off 138ms",
                "286 B tag 0123456789abcdef written→hand-off 138ms Sent [quic-loop-0], refused 1× before: " +
                    "WouldBlock at 120us [server-0]",
                "39 B tag fedcba9876543210 written→hand-off 15us Sent [quic-loop-0]",
            ),
            File("${directory.path}/TestFlightsTests/$method.handoffs.txt").readLines(),
        )
    }

    @Test
    fun handOffsWithNoTagAreSeparateDatagramsAndPrintAsUnknown() {
        fun unknown(at: Int) = TraceEvent.HandOff(at.milliseconds, 1200.bytes, "Sent", 1.milliseconds, HandOffTag.Unknown)
        val report = HandOffReport.of(listOf(Recording("loop", listOf(unknown(1), unknown(2), unknown(3)))))
        val lines = report.lines().filter { it.isNotBlank() }
        assertEquals("hand-offs: 3 datagrams, 0 refused before the socket took them, longest write→hand-off 1ms", lines.first())
        assertEquals(3, lines.drop(1).count { it == "1200 B tag unknown written→hand-off 1ms Sent [loop]" })
    }

    @Test
    fun aPassingBodyWritesNothingAndKeepsNothing() {
        recordedBlocking { ended(FlightSide.Client, "closed") }
        assertEquals(emptyList(), directory.listFiles()?.toList().orEmpty())
        assertEquals(emptyList(), FlightEvidence.release())
    }

    @Test
    fun aFailureWritesItsWholeTextAndStackAndWhatItsStateNotesReadEachLineCut() {
        val long = "x".repeat(10_000)
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    StateNotes.add("the gate") { "waiting for room" }
                    StateNotes.add("a read that throws") { throw IllegalStateException("unreadable") }
                    throw IllegalStateException("planted $long")
                }
            }
        val method = "aFailureWritesItsWholeTextAndStackAndWhatItsStateNotesReadEachLineCut"
        val thrown = File(directory, "TestFlightsTests/$method.failure.txt").readText()
        assertTrue(thrown.startsWith("java.lang.IllegalStateException: planted xxx"), thrown.take(200))
        assertTrue("more characters cut" in thrown && "TestFlightsTests" in thrown, "the text is cut, the stack kept")
        assertTrue(failure.message.orEmpty().length < 6_000, "the failure's own message is cut too")
        val state = File(directory, "TestFlightsTests/$method.state.txt").readText()
        assertTrue("== the gate ==\nwaiting for room" in state && "unreadable" in state, state)
        val next = assertFailsWith<RecordedFailure> { recordedBlocking { throw IllegalStateException("the next test") } }
        val paths = assertIs<EvidenceWritten.Files>(next.evidence).paths.map { it.text }
        assertTrue(paths.none { it.endsWith(".state.txt") }, "the notes ended with the body that added them: $paths")
    }

    @Test
    fun aFailureWithNoEndedConnectionSaysSo() {
        val failure = assertFailsWith<RecordedFailure> { recordedBlocking { throw IllegalStateException("planted") } }
        assertEquals(
            listOf("failure.txt", "jobs.txt").map { "${directory.path}/TestFlightsTests/aFailureWithNoEndedConnectionSaysSo.$it" },
            assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text },
        )
    }

    @Test
    fun aHungBodysFailureListsEveryCoroutineItLeftAndWhereEachIsSuspended() {
        val gate = CompletableDeferred<Unit>()
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    launch(CoroutineName("stuck-reader")) { neverArrives(gate) }
                    withTimeout(50.milliseconds) { CompletableDeferred<Unit>().await() }
                }
            }
        assertIs<TimeoutCancellationException>(failure.cause)
        val method = "aHungBodysFailureListsEveryCoroutineItLeftAndWhereEachIsSuspended"
        val path = "${directory.path}/TestFlightsTests/$method.coroutines.txt"
        assertTrue(path in assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text })
        assertTrue(path in failure.message.orEmpty(), "the failure names the dump: ${failure.message}")
        val text = File(path).readText()
        assertTrue("stuck-reader" in text && "neverArrives" in text, "the dump names the suspended coroutine and its frame: $text")
        assertEquals(
            listOf(
                "{\"test\":\"TestFlightsTests.$method\",\"lane\":\"a-job:a-module:jvmTest\"," +
                    "\"files\":[\"TestFlightsTests/$method.failure.txt\",\"TestFlightsTests/$method.coroutines.txt\"," +
                    "\"TestFlightsTests/$method.jobs.txt\"," +
                    "\"TestFlightsTests/$method.resumes.txt\"]}",
            ),
            File(directory, "manifest.jsonl").readLines(),
        )
    }

    @Test
    fun aHungBodysFailureListsItsJobTreeWithEachNamedChildActive() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    launch(CoroutineName("reader")) { awaitCancellation() }
                    launch(CoroutineName("writer")) { awaitCancellation() }
                    withTimeout(50.milliseconds) { awaitCancellation() }
                }
            }
        val method = "aHungBodysFailureListsItsJobTreeWithEachNamedChildActive"
        val path = "${directory.path}/TestFlightsTests/$method.jobs.txt"
        assertTrue(
            path in
                assertIs<EvidenceWritten.Files>(failure.evidence).paths.map {
                    it.text
                },
            "the jobs file is listed: ${failure.evidence.note}",
        )
        assertTrue(path in failure.message.orEmpty(), "the failure names the jobs file: ${failure.message}")
        val lines = File(path).readLines()
        for (name in listOf("reader", "writer")) {
            assertTrue(lines.any { name in it && "Active" in it }, "$name is listed Active: $lines")
        }
        assertTrue(File(directory, "manifest.jsonl").readText().contains("$method.jobs.txt"))
    }

    @Test
    fun aHungBodysFailureListsEachCoroutinesResumesWithTheStuckOneLastSuspendedAndNeverResumed() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    // Both run on ONE thread: the ticker's first step can only run after the stuck one has left that thread, which is
                    // when its suspension is recorded. So every resume the ticker records is after the stuck one's last event, whatever
                    // the host's speed, and the count of resumes is set by TICKS alone.
                    val oneThread = Dispatchers.Default.limitedParallelism(1)
                    val ticked = CompletableDeferred<Unit>()
                    launch(oneThread + CoroutineName("stuck-reader")) {
                        neverArrives(CompletableDeferred())
                    }
                    launch(oneThread + CoroutineName("ticker")) {
                        repeat(TICKS) { delay(1) }
                        ticked.complete(Unit)
                        awaitCancellation()
                    }
                    ticked.await()
                    withTimeout(50.milliseconds) { awaitCancellation() }
                }
            }
        val method = "aHungBodysFailureListsEachCoroutinesResumesWithTheStuckOneLastSuspendedAndNeverResumed"
        val path = "${directory.path}/TestFlightsTests/$method.resumes.txt"
        assertTrue(
            path in assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text },
            "the trail is listed: ${failure.evidence.note}",
        )
        assertTrue(path in failure.message.orEmpty(), "the failure names the trail: ${failure.message}")
        assertTrue(File(directory, "manifest.jsonl").readText().contains("\"TestFlightsTests/$method.resumes.txt\""))
        val text = File(path).readText()
        val stuck = blockOf(text, "stuck-reader")
        val ticker = blockOf(text, "ticker")
        val stuckLast = stuck.last()
        assertTrue(stuckLast.startsWith("  last: SUSPENDED on DefaultDispatcher-worker-"), "the stuck one last suspended: $stuck")
        assertTrue("never resumed" in stuckLast, "the stuck one was never resumed: $stuckLast")
        assertTrue(stuck.dropLast(1).last().contains(" SUSPENDED on "), "its last kept event is the suspension: $stuck")
        val stuckAt = secondsOf(stuck.dropLast(1).last())
        val later = ticker.dropLast(1).filter { " RESUMED on " in it && secondsOf(it) > stuckAt }
        assertTrue(later.size > 10, "the ticker kept resuming after the stuck one suspended: ${ticker.takeLast(5)}")
        // The ticker's counted resumes fit in the ring: nothing the body recorded was dropped.
        assertTrue(text.lines().first().contains("none dropped"), "the ring covered the whole hang: ${text.lines().first()}")
    }

    @Test
    fun aBodyThatEndedMoreCoroutinesThanTheTrailNamesListsTheNewestEndedOnesNotTheFirst() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    // More ended coroutines than a dump names, on the body's one thread: each round's thread leaves it, and so
                    // records its end, before the body resumes from the join and launches the next.
                    for (round in 0 until 2_100) launch(CoroutineName("round-$round")) { }.join()
                    withTimeout(50.milliseconds) { awaitCancellation() }
                }
            }
        val method = "aBodyThatEndedMoreCoroutinesThanTheTrailNamesListsTheNewestEndedOnesNotTheFirst"
        val path = "${directory.path}/TestFlightsTests/$method.resumes.txt"
        assertTrue(
            path in assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text },
            "the trail is listed: ${failure.evidence.note}",
        )
        val named = File(path).readLines().filter { it.startsWith("#") }.map { it.split(' ')[1] }
        val rounds = named.filter { it.startsWith("round-") }
        assertEquals("round-2099", rounds.first(), "the last to end is named first: ${rounds.take(3)}")
        assertTrue("round-0" !in rounds, "the first to end is past the dump's bound: ${rounds.takeLast(3)}")
    }

    @Test
    fun noTrailIsKeptWhenTheTaskLeavesCoroutineDumpsOff() {
        val before = System.getProperty("core.coroutines.dump")
        System.clearProperty("core.coroutines.dump")
        try {
            val failure =
                assertFailsWith<RecordedFailure> {
                    recordedBlocking {
                        launch(Dispatchers.Default + CoroutineName("stuck-reader")) { awaitCancellation() }
                        withTimeout(50.milliseconds) { awaitCancellation() }
                    }
                }
            val paths = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }
            assertTrue(paths.none { it.endsWith(".resumes.txt") }, "no trail without the switch: $paths")
        } finally {
            if (before != null) System.setProperty("core.coroutines.dump", before)
        }
    }

    @Test
    fun aFailureCapturedWhereItIsDetectedShowsTheSiblingStillSuspendedBeforeTheFailureCancelsIt() {
        val method = "aFailureCapturedWhereItIsDetectedShowsTheSiblingStillSuspendedBeforeTheFailureCancelsIt"
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    // As a test's body waits for the coroutines it runs: their failure reaches it through the scope.
                    coroutineScope {
                        launch(Dispatchers.Default + CoroutineName("waiting-reader")) { neverArrives(CompletableDeferred()) }
                        launch(Dispatchers.Default + CoroutineName("ticker")) { while (true) delay(1) }
                        launch(Dispatchers.Default + CoroutineName("detector")) {
                            delay(300.milliseconds)
                            assertIs<Captured.Taken>(captureNow("the reader went silent"))
                            assertSame(Captured.Earlier, captureNow("a second detection"), "once per body")
                            throw AssertionError("the reader went silent")
                        }
                    }
                }
            }
        val dir = "${directory.path}/TestFlightsTests/$method"
        val paths = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }
        for (name in listOf("detected.coroutines.txt", "detected.jobs.txt", "detected.resumes.txt", "detected.threads.txt")) {
            assertTrue("$dir.$name" in paths, "the detection wrote $name: $paths")
            assertTrue("$dir.$name" in failure.message.orEmpty(), "the failure names $name: ${failure.message}")
        }
        assertTrue(paths.none { it == "$dir.coroutines.txt" || it == "$dir.resumes.txt" }, "the aftermath is not taken again: $paths")

        val coroutines = File("$dir.detected.coroutines.txt").readLines()
        val at = coroutines.indexOfFirst { "\"waiting-reader#" in it }
        assertTrue(at >= 0 && "state: SUSPENDED" in coroutines[at], "the sibling is listed suspended: $coroutines")
        assertTrue(coroutines.drop(at + 1).takeWhile { it.isNotBlank() }.any { "neverArrives" in it }, "with its frame: $coroutines")

        val jobs = File("$dir.detected.jobs.txt").readText()
        assertTrue(jobs.startsWith("detected at +0 s (the reader went silent)"), jobs)
        assertTrue("waiting-reader StandaloneCoroutine Active" in jobs, jobs)

        val resumes = File("$dir.detected.resumes.txt").readText()
        val waiting = blockOf(resumes.substringAfter('\n'), "waiting-reader")
        assertTrue(waiting.first().contains("Active"), "its job still active when taken: $waiting")
        assertTrue(
            waiting.last().startsWith("  last: SUSPENDED on DefaultDispatcher-worker-") && "never resumed" in waiting.last(),
            "$waiting",
        )
        assertTrue(waiting.dropLast(1).last().contains(" SUSPENDED on "), "its last kept event is the suspension: $waiting")
        assertTrue(waiting.none { " ENDED " in it || "Cancel" in it }, "nothing of the cancellation: $waiting")

        val manifest = File(directory, "manifest.jsonl").readLines()
        assertEquals(2, manifest.size, "the detection's line, then the failure's: $manifest")
        assertTrue("\"detected\":\"+0s\"" in manifest[0] && "$method.detected.resumes.txt" in manifest[0], manifest[0])
        assertTrue("\"detected\"" !in manifest[1], manifest[1])
    }

    @Test
    fun aCaptureOutsideARecordedBodyTakesNothing() {
        assertSame(Captured.NoBody, captureNow("no body"))
        assertEquals(emptyList(), directory.listFiles()?.toList().orEmpty())
    }

    @Test
    fun aBodyGivenALargerRingHoldsThatManyEvents() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking(ResumeTrailEvents(65_536)) {
                    launch(Dispatchers.Default + CoroutineName("held")) { awaitCancellation() }
                    withTimeout(50.milliseconds) { awaitCancellation() }
                }
            }
        val path = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }.single { it.endsWith(".resumes.txt") }
        val first = File(path).readLines().first()
        assertTrue(first.startsWith("resume trail: a ring of 65536 events"), first)
    }

    /** The lines of [name]'s block in a resumes file: its header, its events, its `last:` line. */
    private fun blockOf(
        text: String,
        name: String,
    ): List<String> {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.startsWith("#") && it.split(' ').getOrNull(1) == name }
        assertTrue(start >= 0, "$name has a block: $text")
        val end = (start + 1 until lines.size).firstOrNull { !lines[it].startsWith("  ") } ?: lines.size
        return lines.subList(start, end)
    }

    private fun secondsOf(event: String): Double =
        event
            .trim()
            .removePrefix("+")
            .substringBefore(' ')
            .toDouble()

    private suspend fun neverArrives(gate: CompletableDeferred<Unit>): Int {
        gate.await()
        return 1
    }

    @Test
    fun aNestedBodysFailurePassesThroughUnchangedToTheOutermost() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    ended(FlightSide.Client, "closed")
                    assertFailsWith<IllegalStateException> { recordedBlocking { throw IllegalStateException("inner") } }
                    throw IllegalStateException("outer")
                }
            }
        assertEquals(
            3,
            assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }.size,
            "the failure, the job tree and the trace",
        )
    }

    @Test
    fun aSkippedBodyIsNotAFailure() {
        assertFailsWith<AssumptionViolatedException> {
            recordedBlocking {
                ended(FlightSide.Client, "closed")
                throw AssumptionViolatedException("skipped")
            }
        }
        assertEquals(emptyList(), directory.listFiles()?.toList().orEmpty())
    }

    @Test
    fun aRunnersKeepingIsWrittenByTheBodyThatFailsInsideIt() {
        TestFlights.begin()
        ended(FlightSide.Server, "before the body")
        val failure = assertFailsWith<RecordedFailure> { recordedBlocking { throw IllegalStateException("planted") } }
        assertEquals(
            3,
            assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }.size,
            "the failure, the job tree and the trace",
        )
        assertSame(EvidenceWritten.NoConnections, TestFlights.failed(TestName("TestFlightsTests", "runner")))
        assertEquals(1, File(directory, "manifest.jsonl").readLines().size, "the runner adds no second line")
    }

    @Test
    fun aRecordedTestFailureNamesItsFiles() {
        val failure =
            assertFailsWith<RecordedFailure> {
                recordedTest {
                    ended(FlightSide.Client, "closed")
                    throw IllegalStateException("planted")
                }
            }
        // runTest's own timeout watchdog is a suspended coroutine, so its dump is listed beside the trace.
        val paths = assertIs<EvidenceWritten.Files>(failure.evidence).paths.map { it.text }
        val prefix = "${directory.path}/TestFlightsTests/aRecordedTestFailureNamesItsFiles"
        assertEquals(listOf("$prefix.failure.txt", "$prefix.coroutines.txt", "$prefix.jobs.txt", "$prefix.client-0.trace"), paths)
        for (path in paths) assertTrue(File(path).isFile)
    }

    @Test
    fun aFailedTestAppendsItsLaneAndFilesToTheManifestIncludingTheQlogItWrote() {
        val qlog = File(directory, "qlog").apply { mkdirs() }
        System.setProperty("quic.qlog.dir", qlog.path)
        assertFailsWith<RecordedFailure> {
            recordedBlocking {
                File(qlog, "quiche-client-1.sqlog").writeText("{}")
                ended(FlightSide.Client, "closed")
                throw IllegalStateException("planted")
            }
        }
        System.clearProperty("quic.qlog.dir")
        assertFailsWith<RecordedFailure> { recordedBlocking { throw IllegalStateException("no connection") } }
        val method = "aFailedTestAppendsItsLaneAndFilesToTheManifestIncludingTheQlogItWrote"
        assertEquals(
            listOf(
                "{\"test\":\"TestFlightsTests.$method\",\"lane\":\"a-job:a-module:jvmTest\"," +
                    "\"files\":[\"TestFlightsTests/$method.failure.txt\",\"TestFlightsTests/$method.jobs.txt\"," +
                    "\"TestFlightsTests/$method.client-0.trace\",\"qlog/quiche-client-1.sqlog\"]}",
                "{\"test\":\"TestFlightsTests.$method\",\"lane\":\"a-job:a-module:jvmTest\"," +
                    "\"files\":[\"TestFlightsTests/$method.failure.txt\",\"TestFlightsTests/$method.jobs.txt\"]}",
            ),
            File(directory, "manifest.jsonl").readLines(),
        )
    }

    @Test
    fun aQlogWrittenInTheBlockIsCollectedWhateverClockStampedItsModifiedTime() {
        val manifest =
            failedBlockLeaving(
                before = {},
                during = { qlog ->
                    File(qlog, "new.sqlog").apply {
                        writeText("{}")
                        setLastModified(1_000L)
                    }
                },
            )
        assertTrue("qlog/new.sqlog" in manifest, manifest)
    }

    @Test
    fun aQlogPresentBeforeTheBlockAndUnchangedIsNotCollected() {
        val manifest =
            failedBlockLeaving(
                before = { qlog -> File(qlog, "old.sqlog").writeText("{}") },
                during = { qlog -> File(qlog, "new.sqlog").writeText("{}") },
            )
        assertTrue("qlog/new.sqlog" in manifest, manifest)
        assertTrue("qlog/old.sqlog" !in manifest, manifest)
    }

    @Test
    fun aQlogPresentBeforeTheBlockAndGrownInItIsCollectedEvenWithAnOlderModifiedTime() {
        val manifest =
            failedBlockLeaving(
                before = { qlog -> File(qlog, "old.sqlog").writeText("{}") },
                during = { qlog ->
                    File(qlog, "old.sqlog").apply {
                        appendText("{}")
                        setLastModified(1_000L)
                    }
                },
            )
        assertTrue("qlog/old.sqlog" in manifest, manifest)
    }

    /** Runs a failing recorded block with a qlog directory: [before] fills it first, [during] inside the block. Returns the manifest. */
    private fun failedBlockLeaving(
        before: (File) -> Unit,
        during: (File) -> Unit,
    ): String {
        val qlog = File(directory, "qlog").apply { mkdirs() }
        before(qlog)
        System.setProperty("quic.qlog.dir", qlog.path)
        try {
            assertFailsWith<RecordedFailure> {
                recordedBlocking {
                    during(qlog)
                    ended(FlightSide.Client, "closed")
                    throw IllegalStateException("planted")
                }
            }
        } finally {
            System.clearProperty("quic.qlog.dir")
        }
        return File(directory, "manifest.jsonl").readText()
    }

    private companion object {
        /** The ticker's resumes after the stuck coroutine started: the trail must show more than ten of them. */
        const val TICKS = 100
    }
}

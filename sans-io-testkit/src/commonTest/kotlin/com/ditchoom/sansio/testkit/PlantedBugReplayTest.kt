@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The one thing that proves recording, the file and play together: a run of a machine with a planted bug is recorded, saved
 * to a file, read back, and played, and fails the same way; the same file played against the fixed machine passes.
 */
class PlantedBugReplayTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()

    /** The failing run: the peer's `1234` arrives cut in two, and the app asks for the total. Answers the saved file. */
    private fun failingRunSavedToAFile(): PlatformBuffer = failingRun(note = "", chatter = false)

    private fun failingRun(
        note: String,
        chatter: Boolean,
    ): PlatformBuffer {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory)
        val recorder = Recorder(2.MiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, memory)
        val tickets = Tickets(bug = true)
        val session = tickets.session()
        val run = session.startOn(transport)
        val link = transport.open()
        val total = tickets.Total(session, com.ditchoom.sansio.Seq(0), note)
        session.reserve(total, { error("full") }, { error("ended") }) { place ->
            assertEquals(0L, place.raw)
            val _ = session.submit(place)
        }
        transport.advance(1_000)
        if (chatter) {
            // A cookie the peer sent, cut between two reads, and more tickets the failure does not need.
            link.feed("NOTE sid=9f8e")
            transport.advance(500)
            link.feed("7d6c\nTICKET 1\n")
            transport.advance(500)
            link.feed("TICKET 2\nTICKET 3\n")
            transport.advance(2_000_000_000)
        }
        link.feed("TICKET 12")
        transport.advance(2_000)
        link.feed("34\nTICKET 7\n")
        transport.advance(3_000)
        link.finish()
        assertTrue(run.isOver)
        assertTrue(tickets.broken == 1, "the bug counted the cut line")
        if (!chatter) assertEquals(53L, tickets.answers().single().answer, "the bug: 12 + 34 + 7, not 1234 + 7")
        val saved = recorder.recording().encode(memory, tickets.name, RealBytesOnCi.Allow)
        recorder.release()
        return saved
    }

    /** What the app's regression test insists on: the peer meant 1234. */
    private fun theRegressionTest(played: Played) = assertEquals(1241L, played.call(0).answer, "the total of the peer's tickets")

    @Test
    fun theFailingRunFailsTheSameWayFromItsFile_andPassesOnceTheBugIsFixed() {
        val file = failingRunSavedToAFile()

        // The bug is still there: the recording is followed to its end, and the app's test fails with the answer it failed with.
        val failure =
            assertFailsWith<AssertionError> {
                replayTest(recordingOf(file), Tickets(bug = true), memory) { played ->
                    assertEquals(ReplayResult.Same, played.result, "$played")
                    theRegressionTest(played)
                }
            }
        assertTrue("53" in failure.message.orEmpty(), failure.message)

        // The bug is fixed: the same file, the new code does something else, and the app's test passes.
        var report = ""
        replayTest(recordingOf(file), Tickets(bug = false), memory) { played ->
            report = "$played"
            assertIs<ReplayResult.Different>(played.result)
            theRegressionTest(played)
        }
        assertTrue("recorded:" in report && "played:" in report, report)

        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount(), "every copy of the recording was given back")
    }

    @Test
    fun theReportNamesTheFirstDifference_whichInput_whatTime_whatWasExpectedAndWhatCame() {
        val file = failingRunSavedToAFile()
        val read = RecordingFile.read(file, memory)
        assertIs<ReadBack.Replayable>(read)
        val played = play(read, Tickets(bug = false), memory)
        val result = played.result
        assertIs<ReplayResult.Different>(result)
        // The first read ends inside the line: the old code counted it and wrote its OK, the fixed code keeps it unread.
        assertEquals(1_000, result.at.raw)
        assertTrue("session#" in result.session.name)
        assertTrue(result.recorded.startsWith("wanted") || result.recorded.startsWith("wrote"), result.recorded)
        assertTrue(result.recorded != result.played, "${result.recorded} vs ${result.played}")
        played.close()
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun aRecordingMadeByAnotherMachineIsRefusedBeforeItsBytesAreRead() {
        val file = failingRunSavedToAFile()
        val other =
            object : com.ditchoom.sansio.Protocol("tickets/2") {
                private val tickets = Tickets(bug = false)
                override val bytesEncoding: com.ditchoom.sansio.BytesEncoding get() = tickets.bytesEncoding

                override fun newSession(onMessage: (Any) -> Unit) = tickets.newSession(onMessage)
            }
        val refused = assertFailsWith<ReplayRefused.OtherMachine> { replayTest(recordingOf(file), other, memory) }
        assertEquals("tickets/1", refused.recorded)
        assertEquals("tickets/2", refused.wanted)
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun aCutFileIsRefusedAndNeverPlaysAsAShorterRecording() {
        val file = failingRunSavedToAFile()
        val whole = file.limit()
        val cut = memory.allocate((whole - 5).bytes)
        cut.write(file, 0, whole - 5)
        cut.resetForRead()
        val refused = assertFailsWith<ReplayRefused.Unreadable> { replayTest(recordingOf(cut), Tickets(bug = true), memory) }
        assertEquals(com.ditchoom.sansio.ReadFailure.CutShort, refused.failure)
        cut.freeNativeMemory()
        file.freeNativeMemory()
        memory.assertNoneLive()
    }

    @Test
    fun theSameRecordingPlaysAgainAndAgain() {
        val file = failingRunSavedToAFile()
        val read = RecordingFile.read(file, memory)
        assertIs<ReadBack.Replayable>(read)
        repeat(3) {
            val played = play(read, Tickets(bug = true), BufferFactory.managed())
            assertEquals(ReplayResult.Same, played.result, "$played")
            played.close()
        }
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    private var played: Tickets? = null

    private fun withTheBug(): Tickets = Tickets(bug = true).also { played = it }

    private fun withTheFix(): Tickets = Tickets(bug = false).also { played = it }

    private fun brokenLines(unused: Played): Verdict<BrokenLines> {
        val n = played!!.takeBroken()
        return if (n == 0) Verdict.Passes else Verdict.Fails(BrokenLines(n))
    }

    private fun contains(
        file: PlatformBuffer,
        text: String,
    ): Boolean = (0..file.limit() - text.length).any { i -> text.indices.all { file[i + it] == text[it].code.toByte() } }

    /**
     * The whole road of a failure: recorded, cut down, scrubbed, saved, and played from the file. Fails with the bug, passes with
     * the fix, and the secrets are not in the file.
     */
    @Test
    fun recordedCutDownScrubbedSavedAndPlayedFromTheFile() {
        val bearer = "Bearer s3cr3t-T0KEN"
        val cookie = "sid=9f8e7d6c"
        val original = failingRun("Authorization: $bearer", chatter = true)
        val read = RecordingFile.read(original, memory)
        assertIs<ReadBack.Replayable>(read)

        val cut = assertIs<CutDown.Cut<BrokenLines>>(shrinkRecording(read, withTheBug(), memory, check = ::brokenLines))
        val scrubbed =
            assertIs<Scrubbed.Done<BrokenLines>>(
                scrubbed(cut.recording, withTheBug(), Secrets.of(bearer, cookie), memory = memory, check = ::brokenLines),
            )
        val saved = scrubbed.recording.encode(memory)
        println(
            "recording: ${original.limit()} B, ${cut.before.facts} facts -> cut ${cut.after.facts} facts -> saved ${saved.limit()} B, ${scrubbed.overwritten.inWholeBytes} B overwritten, ${cut.tries} tries",
        )
        assertTrue(contains(original, bearer) && contains(original, "9f8e") && contains(original, "7d6c"), "the original has the secrets")
        assertFalse(
            contains(saved, bearer) || contains(saved, "s3cr3t") || contains(saved, "9f8e") || contains(saved, "7d6c"),
            "the saved file has none",
        )
        assertTrue(saved.limit() < original.limit(), "smaller: ${saved.limit()} of ${original.limit()}")

        // The cut found the secrets beside the point and left them out; scrubbing the whole recording overwrites them where they are,
        // the cookie cut between two arrivals included.
        val whole =
            assertIs<Scrubbed.Done<BrokenLines>>(
                scrubbed(read, withTheBug(), Secrets.of(bearer, cookie), memory = memory, check = ::brokenLines),
            )
        assertEquals((bearer.length + cookie.length).toLong(), whole.overwritten.inWholeBytes)
        val wholeFile = whole.recording.encode(memory)
        assertFalse(
            contains(wholeFile, bearer) || contains(wholeFile, "s3cr3t") || contains(wholeFile, "9f8e") || contains(wholeFile, "7d6c"),
        )
        wholeFile.freeNativeMemory()
        whole.recording.release()

        // From the saved file alone: the bug fails the same way, the fix passes.
        val again = RecordingFile.read(saved, memory)
        assertIs<ReadBack.Replayable>(again)
        val buggy = play(again, withTheBug(), memory)
        assertEquals(ReplayResult.Same, buggy.result, "$buggy")
        assertEquals(Verdict.Fails(BrokenLines(1)), brokenLines(buggy))
        buggy.close()
        val fixed = play(again, withTheFix(), memory)
        assertEquals(Verdict.Passes, brokenLines(fixed))
        fixed.close()

        again.release()
        scrubbed.recording.release()
        cut.recording.release()
        read.release()
        saved.freeNativeMemory()
        original.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }
}

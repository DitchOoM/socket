@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    private fun failingRunSavedToAFile(): PlatformBuffer {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory)
        val recorder = Recorder(2.MiB, WhenFull.Stop)
        transport.replaying = Replaying.of(recorder, clock, memory)
        val tickets = Tickets(bug = true)
        val session = tickets.session()
        val run = session.startOn(transport)
        val link = transport.open()
        val total = tickets.Total(session.driven.at, com.ditchoom.sansio.Seq(0))
        session.reserve(total, { error("full") }, { error("ended") }) { place ->
            assertEquals(0L, place.raw)
            val _ = session.submit(place)
        }
        transport.advance(1_000)
        link.feed("TICKET 12")
        transport.advance(2_000)
        link.feed("34\nTICKET 7\n")
        transport.advance(3_000)
        link.finish()
        assertTrue(run.isOver)
        assertEquals(53L, tickets.answers().single().answer, "the bug: 12 + 34 + 7, not 1234 + 7")
        val saved = recorder.recording().encode(memory, tickets.machine, RealBytesOnCi.Allow)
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
                    assertEquals(Course.Followed, played.course, "$played")
                    theRegressionTest(played)
                }
            }
        assertTrue("53" in failure.message.orEmpty(), failure.message)

        // The bug is fixed: the same file, the new code does something else, and the app's test passes.
        var report = ""
        replayTest(recordingOf(file), Tickets(bug = false), memory) { played ->
            report = "$played"
            assertIs<Course.Left>(played.course)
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
        val course = played.course
        assertIs<Course.Left>(course)
        // The first read ends inside the line: the old code counted it and wrote its OK, the fixed code keeps it unread.
        assertEquals(1_000, course.at.raw)
        assertTrue("session#" in course.session.name)
        assertTrue(course.recorded.startsWith("wanted") || course.recorded.startsWith("wrote"), course.recorded)
        assertTrue(course.recorded != course.played, "${course.recorded} vs ${course.played}")
        played.close()
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun aRecordingMadeByAnotherMachineIsRefusedBeforeItsBytesAreRead()  {
        val file = failingRunSavedToAFile()
        val other =
            object : com.ditchoom.sansio.Player by Tickets(bug = false) {
                override val machine: String get() = "tickets/2"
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
            assertEquals(Course.Followed, played.course, "$played")
            played.close()
        }
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }
}

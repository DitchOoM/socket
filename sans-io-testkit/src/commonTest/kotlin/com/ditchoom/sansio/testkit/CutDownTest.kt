@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The way the tickets failed: this many lines were counted as the read cut them. A typed value, compared with `==`. */
data class BrokenLines(
    val count: Int,
)

/** A run of two sessions with the planted bug in one: six calls' worth of noise, long quiet times, and one cut line. */
class CutDownTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()

    /** Two connections to two peers: A's `TICKET 12` arrives cut in two; B's lines arrive whole. Both ask twice (A) and once (B). */
    private fun noisyRunSavedToAFile(): PlatformBuffer {
        val clock = VirtualClock()
        val recorder = Recorder(4.MiB, WhenFull.Stop)
        val tickets = Tickets(bug = true)

        fun connect(): Triple<Session, VirtualTransport, MachineHarness> {
            val transport = VirtualTransport(clock, memory)
            transport.replaying = Replaying.of(recorder, clock, memory)
            val session = tickets.session()
            session.startOn(transport)
            return Triple(session, transport, transport.open())
        }

        fun ask(session: Session) {
            val total = tickets.Total(session, Seq(0))
            session.reserve(total, { error("full") }, { error("ended") }) { place ->
                val _ = session.submit(place)
            }
        }
        val (a, ta, la) = connect()
        val (b, tb, lb) = connect()
        ask(a)
        ask(a)
        ask(b)
        for (i in 1..5) {
            ta.advance(5_000_000_000)
            la.feed("TICKET $i\n")
            tb.advance(3_000_000_000)
            lb.feed("TICKET ${i * 10}\n")
        }
        ta.advance(7_000_000_000)
        la.feed("TICKET 12")
        ta.advance(2_000_000_000)
        la.feed("34\n")
        for (i in 6..9) {
            ta.advance(4_000_000_000)
            la.feed("TICKET $i\n")
        }
        ta.advance(1_000_000_000)
        la.finish()
        tb.advance(1_000_000_000)
        lb.finish()
        check(tickets.broken == 1) { "the planted bug counts one cut line, counted ${tickets.broken}" }
        val saved = recorder.recording().encode(memory, tickets.name, RealBytesOnCi.Allow)
        recorder.release()
        return saved
    }

    private var played: Tickets? = null

    private fun bugged(): Tickets = Tickets(bug = true).also { played = it }

    private fun fixed(): Tickets = Tickets(bug = false).also { played = it }

    private fun failsWithBrokenLines(unused: Played): Verdict<BrokenLines> {
        val n = played!!.takeBroken()
        return if (n == 0) Verdict.Passes else Verdict.Fails(BrokenLines(n))
    }

    private fun readFile(file: PlatformBuffer): ReadBack.Replayable {
        val read = RecordingFile.read(file, memory)
        assertIs<ReadBack.Replayable>(read)
        return read
    }

    @Test
    fun aNoisyRecordingIsCutDownToTheCutLine_andKeepsFailingTheSameWay() {
        val file = noisyRunSavedToAFile()
        val read = readFile(file)
        val cut = shrinkRecording(read, bugged(), memory, check = ::failsWithBrokenLines)
        assertIs<CutDown.Cut<BrokenLines>>(cut)
        println("shrinkRecording: ${cut.before} -> ${cut.after} in ${cut.tries} tries")
        assertEquals(BrokenLines(1), cut.why)
        assertEquals(Stopped.Finished, cut.stopped)
        assertTrue(cut.before.facts > 60, "${cut.before}")
        assertTrue(cut.after.facts <= 8, "${cut.after}")
        assertEquals(1, cut.after.sessions)

        // It fails the same way from its own file, and follows itself; with the bug fixed it passes.
        val again = shrinkRecording(cut.recording, bugged(), memory, check = ::failsWithBrokenLines)
        assertIs<CutDown.Cut<BrokenLines>>(again)
        assertEquals(cut.after, again.after, "nothing more to cut")
        again.recording.release()
        val followed = play(cut.recording, bugged(), memory)
        assertEquals(ReplayResult.Same, followed.result, "$followed")
        assertEquals(Verdict.Fails(BrokenLines(1)), failsWithBrokenLines(followed))
        followed.close()
        val fixedRun = play(cut.recording, fixed(), memory)
        assertEquals(Verdict.Passes, failsWithBrokenLines(fixedRun))
        fixedRun.close()

        cut.recording.release()
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount(), "every copy of every attempt was given back")
    }

    @Test
    fun theSameRecordingIsCutTheSameWayEveryTime() {
        val file = noisyRunSavedToAFile()
        val read = readFile(file)
        val one = assertIs<CutDown.Cut<BrokenLines>>(shrinkRecording(read, bugged(), memory, check = ::failsWithBrokenLines))
        val two = assertIs<CutDown.Cut<BrokenLines>>(shrinkRecording(read, bugged(), memory, check = ::failsWithBrokenLines))
        assertEquals(one.after, two.after)
        assertEquals(one.tries, two.tries)
        val first =
            one.recording.recorder
                .recording()
                .encode(memory, "tickets/1", RealBytesOnCi.Allow)
        val second =
            two.recording.recorder
                .recording()
                .encode(memory, "tickets/1", RealBytesOnCi.Allow)
        assertEquals(first.limit(), second.limit())
        for (i in 0 until first.limit()) assertEquals(first[i], second[i], "byte $i")
        first.freeNativeMemory()
        second.freeNativeMemory()
        one.recording.release()
        two.recording.release()
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun theLimitStopsTheSearch_andTheAnswerSaysSo_andIsStillTheSameFailure() {
        val file = noisyRunSavedToAFile()
        val read = readFile(file)
        val cut = assertIs<CutDown.Cut<BrokenLines>>(shrinkRecording(read, bugged(), memory, CutLimits(3), check = ::failsWithBrokenLines))
        val stopped = assertIs<Stopped.AtLimit>(cut.stopped)
        assertEquals(3, stopped.tries)
        assertTrue(cut.after.facts < cut.before.facts)
        val replay = play(cut.recording, bugged(), memory)
        assertEquals(Verdict.Fails(BrokenLines(1)), failsWithBrokenLines(replay))
        replay.close()
        cut.recording.release()
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun aRecordingThatDoesNotFailIsNotCut() {
        val file = noisyRunSavedToAFile()
        val read = readFile(file)
        assertIs<CutDown.NotFailing>(shrinkRecording(read, fixed(), memory, check = ::failsWithBrokenLines))
        read.release()
        file.freeNativeMemory()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun aLimitOutsideItsRangeIsRefused() {
        assertFailsWith<CutLimitOutOfRange> { CutLimits(0) }
    }
}

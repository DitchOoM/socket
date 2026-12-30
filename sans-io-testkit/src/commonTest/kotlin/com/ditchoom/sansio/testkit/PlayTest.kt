@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.FlushEnded
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Handed
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.finish
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ProtocolAuthor::class)
private object NoRoute : Failure {
    override val kind: FailureKind get() = FailureKind.noConnection

    override fun toString(): String = "Failure/NoRoute"
}

private val RetryAfter50 = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 50)) })

/**
 * A recording of a session on the kit's own pump plays on virtual time, on one thread, and the new code answers what the old
 * code answered: bytes in pieces, turns, calls, a cancel, a kept slice and its release, timers, a close, links ending in
 * different ways, redials, and several sessions in one recording.
 */
class PlayTest {
    private val memory = LiveBuffers()
    private val segments = openSegmentCount()
    private val clock = VirtualClock()
    private val recorder = Recorder(2.MiB, WhenFull.Stop)

    private fun transport(): VirtualTransport =
        VirtualTransport(clock, memory).also { it.replaying = Replaying.of(recorder, clock, memory) }

    private fun text(s: String) = s.toReadBuffer()

    /** One long link on the kit's pump. */
    private fun longSession(echoes: Echoes) {
        val transport = transport()
        val session = echoes.session()
        val run = session.startOn(transport)
        val link = transport.open()
        transport.advance(10)
        link.feed("abcdefg")
        transport.advance(10)
        link.feed(text("h"), Mark.EndOfMessage)
        val _ = echoes.say(session, "hello")
        transport.advance(10)
        val doomed = echoes.Say(session, session.driven.at, "never settled")
        session.reserve(doomed, { error("full") }, { error("ended") }) { doomed.seq = it }
        assertEquals(com.ditchoom.sansio.Settle.Settled, session.abandon(doomed.seq))
        link.feed("KEEP")
        transport.advance(150)
        link.room(7)
        session.close(1.seconds, EndCode.None)
        link.end(End.PeerFinished)
        assertTrue(run.isOver)
    }

    @Test
    fun aLongSessionPlaysAndTheNewCodeAnswersWhatTheOldAnswered_downToItsFinalState() {
        val old = Echoes()
        longSession(old)
        val fresh = Echoes()
        val played = play(recorder.recording(), fresh, memory)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered, "every input was delivered")
        assertEquals(old.log.toString(), fresh.log.toString(), "the machine ended in the same state")
        assertTrue(played.inputs > 10, "$played")
        assertTrue(played.covered.inWholeNanoseconds >= 180, "the recorded time passed on the virtual clock: ${played.covered}")
        assertEquals(
            old.answers().map {
                "${it.seq}:${it.answer}"
            },
            played.calls.map { "${it.seq}:${it.answer}" },
            "the call was answered the same",
        )
        played.close()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount(), "every copy was given back")
    }

    @Test
    fun severalLinksAndRedialsOfOneSessionPlayInTheirRecordedPlaces() {
        val old = Echoes(RetryAfter50)
        val transport = transport()
        val session = old.session()
        val run = session.startOn(transport)
        transport.refuse(NoRoute)
        transport.advance(50)
        val first = transport.open()
        transport.advance(10)
        first.feed("abcd")
        first.end(End.Lost(LossKind.NetworkGone))
        transport.advance(50)
        val second = transport.open()
        transport.advance(10)
        second.feed("wxyz")
        transport.advance(120)
        val _ = old.say(session, "after the second dial")
        session.close(1.seconds, EndCode.None)
        second.end(End.PeerFinished)
        assertTrue(run.isOver)
        assertEquals(3, recorder.recording().all.count { it.fact is com.ditchoom.sansio.DialAnswered }, "a refusal and two links")

        val fresh = Echoes(RetryAfter50)
        val played = play(recorder.recording(), fresh, memory)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(old.log.toString(), fresh.log.toString())
        played.close()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    /** A plan of the app that looks at the class of the end: the file has only what the end printed, so the replay takes what the plan said. */
    @Test
    fun aReplayDialsAgainWhereTheRecordedPlanDidAndEndsWhereItGaveUp() {
        fun plan() =
            Reconnect.with { end, _, now ->
                if (end === NoRoute) ReconnectDecision.GiveUp else ReconnectDecision.retryAt(Nanos(now.raw + 50))
            }
        val transport = transport()
        val run = Echoes(plan()).session().startOn(transport)
        transport.refuse(End.Lost(LossKind.NetworkGone))
        transport.advance(50)
        transport.refuse(NoRoute)
        assertTrue(run.isOver)
        val file = recorder.recording().encode(memory, Echoes().name, RealBytesOnCi.Allow)
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        var asked = 0
        val again =
            Echoes(
                Reconnect.with { _, _, now ->
                    asked++
                    ReconnectDecision.retryAt(Nanos(now.raw + 50))
                },
            )
        val played = play(read, again, memory, tail = 1.seconds)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(0, asked, "the recording says what was decided")
        played.close()
        read.release()
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun severalSessionsInOneRecordingPlayTogetherOnOneClock() {
        val a = Echoes()
        val b = Echoes()
        val ta = transport()
        val tb = transport()
        val sa = a.session()
        val sb = b.session()
        val ra = sa.startOn(ta)
        val rb = sb.startOn(tb)
        val la = ta.open()
        clock.advance(5)
        val lb = tb.open()
        la.feed("aaaa")
        clock.advance(7)
        lb.feed("bbbbcccc")
        val _ = a.say(sa, "to a")
        val _ = b.say(sb, "to b")
        clock.advance(60)
        la.end(End.PeerFinished)
        lb.end(End.Lost(LossKind.IdleTimeout))
        assertTrue(ra.isOver && rb.isOver)

        // The player makes a session for each recorded one; the new code's two sessions are told apart by the recording.
        val fresh = Echoes()
        val played = play(recorder.recording(), fresh, memory)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(2, played.calls.size, "both calls were repeated")
        played.close()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun aCallThatDidNotSayWhatItWasLeavesTheRecordingStuck() {
        val old = Echoes()
        val transport = transport()
        val session = old.session()
        val run = session.startOn(transport)
        val link = transport.open()
        val mute =
            object : Op() {
                override fun save(into: CallBuilder) = Unit

                override fun run(now: Nanos) = Unit

                override fun settled(outcome: OpResult) = Unit

                override fun ended(end: com.ditchoom.outcome.Failure) = Unit
            }
        session.reserve(mute, { error("full") }, { error("ended") }) { val _ = session.submit(it) }
        link.end(End.PeerFinished)
        assertTrue(run.isOver)
        val played = play(recorder.recording(), Echoes(), memory)
        val stuck = assertIs<ReplayResult.Stuck>(played.result)
        assertTrue("did not say what it was" in stuck.why, stuck.why)
        played.close()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun aDialAfterTheRecordingEndedIsStuck_theRecordedPeerIsATapeNotAServer() {
        val old = Echoes(RetryAfter50)
        val transport = transport()
        val session = old.session()
        val run = session.startOn(transport)
        val link = transport.open()
        link.feed("abcd")
        link.end(End.Lost(LossKind.NetworkGone))
        assertTrue(!run.isOver)
        assertEquals(Handed.Whole, recorder.finish())
        // The recording was taken while the session waited to dial again: past its end nobody answers.
        val played = play(recorder.recording(), Echoes(RetryAfter50), memory, tail = 1.seconds)
        val stuck = assertIs<ReplayResult.Stuck>(played.result, "$played")
        assertTrue("dialled again" in stuck.why, stuck.why)
        played.close()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun aCutRecordingIsFollowedToItsCutAndSaysSo() {
        val small = Recorder((14 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
        val transport = VirtualTransport(clock, memory).also { it.replaying = Replaying.of(small, clock, memory) }
        val old = Echoes()
        val session = old.session()
        val run = session.startOn(transport)
        val link = transport.open()
        repeat(30) {
            transport.advance(10)
            link.feed("wxyz")
        }
        link.end(End.PeerFinished)
        assertTrue(run.isOver)
        assertIs<Handed.CutAt>(small.recording().handed)
        val played = play(small.recording(), Echoes(), memory)
        assertIs<Handed.CutAt>(played.handed)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertTrue("to its cut" in "$played", "$played")
        played.close()
        small.release()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    /** Thirty words echoed, with a call and a redial between them, in a recording with room for [entries] facts. */
    private fun cutAfter(
        entries: Int,
        sent: SentBytes,
    ): Recorder<FromStart> {
        val small = Recorder((entries * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
        val clock = VirtualClock()
        val transport = VirtualTransport(clock, memory).also { it.replaying = Replaying.of(small, clock, memory, sent) }
        val old = Echoes(RetryAfter50)
        val session = old.session()
        session.startOn(transport)
        val first = transport.open()
        repeat(5) {
            transport.advance(10)
            first.feed("wxyz")
        }
        val _ = old.say(session, "hello")
        transport.advance(10)
        first.end(End.Lost(LossKind.NetworkGone))
        transport.advance(50)
        val second = transport.open()
        repeat(25) {
            transport.advance(10)
            second.feed("wxyz")
        }
        second.end(End.PeerFinished)
        return small
    }

    @Test
    fun aCutRecordingOfTheSameCodeIsTheSameWhereverItIsCut() {
        val wrong = ArrayList<String>()
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            for (entries in 4..90) {
                val small = cutAfter(entries, sent)
                val recording = small.recording()
                assertIs<Handed.CutAt>(recording.handed)
                val played = play(recording, Echoes(RetryAfter50), memory)
                if (played.result !=
                    ReplayResult.Same
                ) {
                    wrong += "$sent, $entries entries, last ${recording.all.last().fact}: ${played.result}"
                }
                played.close()
                small.release()
            }
        }
        assertEquals(emptyList(), wrong, wrong.joinToString("\n"))
        recorder.release()
        memory.assertNoneLive()
    }

    /**
     * The other code greets in the first turn that has room, where the recorded one wrote its first echo: as soon as the recording holds the
     * end of that turn, the cut hides the difference no more.
     */
    @Test
    fun aDifferenceBeforeTheCutIsToldWhereverTheRecordingIsCut() {
        var hidden = 0
        var told = 0
        for (entries in 4..90) {
            val small = cutAfter(entries, SentBytes.Checksum)
            val recording = small.recording()
            val played = play(recording, Echoes(RetryAfter50, greeting = "hi"), memory)
            if (recording.all.any { entry -> entry.fact.let { it is FlushEnded && it.wrote > 0 } }) {
                val result = assertIs<ReplayResult.Different>(played.result, "$entries entries: $played")
                assertTrue(result.recorded.startsWith("wrote 4 B") && result.played.startsWith("wrote 6 B"), "$played")
                told++
            } else {
                assertEquals(ReplayResult.Same, played.result, "$entries entries: $played")
                hidden++
            }
            played.close()
            small.release()
        }
        assertTrue(hidden > 0 && told > 0, "$hidden cuts before the end of that turn, $told after it")
        recorder.release()
        memory.assertNoneLive()
    }

    /** A recording that is whole forgives nothing. */
    @Test
    fun aDifferenceInTheLastTurnOfAWholeRecordingIsTold() {
        val transport = transport()
        val session = Echoes().session()
        session.startOn(transport)
        val link = transport.open()
        transport.advance(10)
        link.feed("wxyz")
        val whole = recorder.recording()
        assertEquals(Handed.Whole, whole.handed)
        val played = play(whole, Echoes(greeting = "hi"), memory)
        assertIs<ReplayResult.Different>(played.result, "$played")
        played.close()
        link.end(End.PeerFinished)
        recorder.release()
        memory.assertNoneLive()
    }
}

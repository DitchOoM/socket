@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.LinkEnded
import com.ditchoom.sansio.LinkFact
import com.ditchoom.sansio.LinkOpened
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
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
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.replaycheck.LeavingLinks
import com.ditchoom.sansio.replaycheck.Tape
import com.ditchoom.sansio.replaycheck.TapeClock
import com.ditchoom.sansio.replaycheck.startOn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val RetryAfterOne = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1)) })

/**
 * A session that leaves a link whose peer broke the rules and dials again at once: the old link says its goodbye, drops what still
 * comes and ends while the new one works. In every order of the two links' events the recording replays the same, and the new link lives.
 */
class TwoLinksReplayTest {
    /** What happens on the link the session has left. */
    private enum class Old { Goodbye, LateBytes, Ends }

    /** What happens on the link it dialled next. */
    private enum class New { Opens, Turn, Bytes, Call }

    private val oldOrders =
        listOf(
            listOf(Old.Goodbye, Old.LateBytes, Old.Ends),
            listOf(Old.LateBytes, Old.Goodbye, Old.Ends),
            listOf(Old.LateBytes, Old.Ends),
            listOf(Old.Goodbye, Old.Ends),
            listOf(Old.Ends),
        )
    private val newOrder = listOf(New.Opens, New.Turn, New.Bytes, New.Call)
    private val ends = listOf(End.PeerFinished, End.PeerReset(EndCode.None), End.Lost(LossKind.NetworkGone))

    /** Every way to merge [a] and [b] that keeps the order of each. */
    private fun <T> merges(
        a: List<T>,
        b: List<T>,
    ): List<List<T>> =
        when {
            a.isEmpty() -> listOf(b)
            b.isEmpty() -> listOf(a)
            else -> merges(a.drop(1), b).map { listOf(a[0]) + it } + merges(a, b.drop(1)).map { listOf(b[0]) + it }
        }

    /** One live run, recorded: the test's own network, on which a turn happens when the test says. */
    private inner class Live(
        private val end: Failure,
        private val echoes: Echoes,
    ) {
        val clock = TapeClock()
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed(), SentBytes.Keep))
        val session = echoes.session()
        val run = session.startOn(tape)
        val old = tape.dial().also { it.open() }
        lateinit var new: Tape.Link

        init {
            val _ = old.flush(ROOM)
            val _ = old.offer("abcd".toReadBuffer(), Mark.None)
            val _ = old.flush(ROOM)
            assertEquals(0, tape.waiting)
            val _ = old.offer("X".toReadBuffer(), Mark.None)
            clock.advanceTo(Nanos(1))
            assertEquals(1, tape.waiting, "the session dials again while the old link is up")
        }

        fun happens(
            what: Enum<*>,
            during: () -> Unit = {},
        ) {
            when (what) {
                Old.Goodbye -> assertEquals("4259453b", old.flush(ROOM, during = during).hex, "BYE;")
                Old.LateBytes -> old.offer("late".toReadBuffer(), Mark.None).let { }
                Old.Ends -> {
                    old.end(end)
                    old.answer(end)
                }
                New.Opens -> new = tape.dial().also { it.open() }
                New.Turn -> new.flush(ROOM, during = during).let { }
                New.Bytes -> new.offer("wxyz".toReadBuffer(), Mark.None).let { }
                New.Call -> echoes.say(session, "hello").let { }
            }
        }

        /** The new link still answers; then the app closes. */
        fun finish(name: String) {
            assertTrue("7778797a" in new.flush(ROOM).hex, "$name: the new link lives")
            val _ = new.flush(ROOM)
            session.close(1.seconds, EndCode.None)
            new.end(End.PeerFinished)
            new.answer(End.PeerFinished)
            assertTrue(run.isOver, name)
        }
    }

    /** [live] played from memory and from its file by a fresh protocol: the same in all, and only the ends that came, on their own links. */
    private fun assertReplays(
        name: String,
        live: Live,
        old: Echoes,
    ) {
        val recording = live.recorder.recording()
        val ended = recording.all.map { it.fact }.filterIsInstance<LinkEnded>()
        assertEquals(listOf(1, 2), ended.map { it.link.raw }, name)
        val fresh = echoes()
        val played = play(recording, fresh)
        assertEquals(ReplayResult.Same, played.result, "$name: $played")
        assertEquals(played.inputs, played.delivered, "$name: every input was delivered")
        assertEquals(old.log.toString(), fresh.log.toString(), name)
        assertEquals(old.answers().map { "${it.seq}:${it.answer}" }, played.calls.map { "${it.seq}:${it.answer}" }, name)
        played.close()
        val file = recording.encode(BufferFactory.managed(), "echo/1", RealBytesOnCi.Allow)
        val back = assertIs<ReadBack.Replayable>(RecordingFile.read(file, BufferFactory.managed()), name)
        assertEquals(
            recording.all
                .map { it.fact }
                .filterIsInstance<LinkFact>()
                .map { "${it::class.simpleName} ${it.link}" },
            back.recorder
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<LinkFact>()
                .map { "${it::class.simpleName} ${it.link}" },
            name,
        )
        val again = play(back, echoes())
        assertEquals(ReplayResult.Same, again.result, "$name, from its file: $again")
        again.close()
        back.release()
        live.recorder.release()
    }

    private fun echoes() = Echoes(RetryAfterOne, ::LeavingLinks)

    // Six tests, each every sixth order of the whole enumeration (a browser run gives a test 2 s; the whole took more there).
    @Test
    fun everyOrderOfTheTwoLinksEventsReplaysTheSame_andTheNewLinkLives0() = everySixthOrderReplays(0)

    @Test
    fun everyOrderOfTheTwoLinksEventsReplaysTheSame_andTheNewLinkLives1() = everySixthOrderReplays(1)

    @Test
    fun everyOrderOfTheTwoLinksEventsReplaysTheSame_andTheNewLinkLives2() = everySixthOrderReplays(2)

    @Test
    fun everyOrderOfTheTwoLinksEventsReplaysTheSame_andTheNewLinkLives3() = everySixthOrderReplays(3)

    @Test
    fun everyOrderOfTheTwoLinksEventsReplaysTheSame_andTheNewLinkLives4() = everySixthOrderReplays(4)

    @Test
    fun everyOrderOfTheTwoLinksEventsReplaysTheSame_andTheNewLinkLives5() = everySixthOrderReplays(5)

    private fun everySixthOrderReplays(remainder: Int) {
        var listed = 0
        var played = 0
        for (oldOrder in oldOrders) {
            for (end in ends) {
                for (order in merges<Enum<*>>(oldOrder, newOrder)) {
                    if (listed++ % 6 != remainder) continue
                    val name = "$order, the old link's end is $end"
                    val old = echoes()
                    val live = Live(end, old)
                    for (event in order) live.happens(event)
                    live.finish(name)
                    assertReplays(name, live, old)
                    played++
                }
            }
        }
        // 3 ends for each merge: 35 of 3 old events with 4 new ones (two orders), 15 of 2 (two), 5 of 1; this test plays its sixth of them.
        val all = 3 * (2 * 35 + 2 * 15 + 5)
        assertEquals(all, listed)
        assertEquals((all - remainder + 5) / 6, played)
    }

    @Test
    fun anEventOfOneLinkInsideTheOthersTurnReplaysTheSame() {
        for (end in ends) {
            for (inside in Old.entries) {
                val name = "$inside of the old link inside a turn of the new, $end"
                val old = echoes()
                val live = Live(end, old)
                live.happens(New.Opens)
                live.happens(New.Bytes)
                val _ = old.say(live.session, "hello")
                live.happens(New.Turn) { live.happens(inside) }
                for (event in Old.entries.drop(inside.ordinal + 1)) live.happens(event)
                live.happens(New.Bytes)
                live.finish(name)
                assertReplays(name, live, old)
            }
            for (inside in listOf(New.Turn, New.Bytes, New.Call)) {
                val name = "$inside of the new link inside the old one's goodbye, $end"
                val old = echoes()
                val live = Live(end, old)
                live.happens(New.Opens)
                live.happens(Old.Goodbye) { live.happens(inside) }
                live.happens(Old.Ends)
                live.happens(New.Bytes)
                live.finish(name)
                assertReplays(name, live, old)
            }
        }
    }

    @Test
    fun aCallPlacedWhileTheMachineWritesIsTheNextTurns() {
        val clock = TapeClock()
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed(), SentBytes.Keep))
        val old = Echoes()
        val session = old.session()
        session.startOn(tape)
        val link = tape.dial()
        link.open()
        val _ = link.flush(ROOM)
        val _ = link.offer("abcd".toReadBuffer(), Mark.None)
        // The turn has taken the calls that waited; this one comes while it writes.
        assertEquals("61626364", link.flush(ROOM, during = { old.say(session, "hello").let { } }).hex)
        assertEquals("68656c6c6f", link.flush(ROOM).hex, "hello")
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        val played = play(recorder.recording(), Echoes())
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered)
        played.close()
        recorder.release()
    }

    /** The second link of a dial was never made: the dial is over with why, and the protocol's transport hears each end where it belongs. */
    @Test
    fun aDialWhoseSecondLinkWasRefusedReplaysTheSame() {
        val clock = TapeClock()
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
        val old = Echoes(runsOn = ::TwoLinksADial)
        val run = old.session().startOn(tape)
        val link = tape.dial()
        link.open()
        val _ = link.flush(ROOM)
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        tape.refuse(End.Lost(LossKind.NetworkGone))
        assertTrue(run.isOver)
        val played = play(recorder.recording(), Echoes(runsOn = ::TwoLinksADial))
        assertEquals(ReplayResult.Same, played.result, "$played")
        played.close()
        recorder.release()
    }

    @Test
    fun aProtocolThatLeavesNoLinkIsToldSo_notWronglyPlayed() {
        val old = echoes()
        val live = Live(End.PeerFinished, old)
        for (event in Old.entries.take(1) + newOrder + Old.Ends) live.happens(event)
        live.finish("a protocol with no transport of its own")
        val played = play(live.recorder.recording(), Echoes(RetryAfterOne))
        val stuck = assertIs<ReplayResult.Stuck>(played.result, "$played")
        assertTrue("the recording leaves link 1 while it is up; echo/1 has no transport of its own" in stuck.why, stuck.why)
        assertTrue("MachineFactory.transport" in stuck.why, stuck.why)
        played.close()
        live.recorder.release()
    }

    /** One dial of the session is two links: the peer ended the first, and the protocol's transport went on to a second. */
    private class TwoLinksADial(
        private val to: Transport,
    ) : Transport by to {
        override suspend fun run(session: Driven): Failure {
            val _ = to.run(session.attempt())
            return to.run(session.attempt())
        }
    }

    @Test
    fun aDialOfTwoLinksInARowReplaysTheSame() {
        val clock = TapeClock()
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
        val old = Echoes(runsOn = ::TwoLinksADial)
        val run = old.session().startOn(tape)
        for (text in listOf("abcd", "wxyz")) {
            val link = tape.dial()
            link.open()
            val _ = link.offer(text.toReadBuffer(), Mark.None)
            val _ = link.flush(ROOM)
            link.end(End.PeerFinished)
            link.answer(End.PeerFinished)
        }
        assertTrue(run.isOver)
        val opened =
            recorder
                .recording()
                .all
                .map { it.fact }
                .filterIsInstance<LinkOpened>()
        assertEquals(listOf(1, 2), opened.map { it.link.raw })
        val fresh = Echoes(runsOn = ::TwoLinksADial)
        val played = play(recorder.recording(), fresh)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(old.log.toString(), fresh.log.toString())
        played.close()
        recorder.release()
    }

    private companion object {
        const val ROOM = 64
    }
}

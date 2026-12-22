@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.End
import com.ditchoom.sansio.replaycheck.LeavingLinks
import com.ditchoom.sansio.replaycheck.Tape
import com.ditchoom.sansio.replaycheck.TapeClock
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals

/** A session that leaves a link and dials again at once has two open: a recording says of each fact which of the two it is about. */
class RecordedLinksTests {
    private val clock = TapeClock()
    private val recorder = Recorder(1.MiB, WhenFull.Stop)
    private val tape = Tape(clock, Replaying.of(recorder, clock, BufferFactory.managed()))
    private val again = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1)) })
    private val echo = Echo(again, ::LeavingLinks)

    @Test
    fun theOldLinksLastFactsAreNotTheNewLinks() {
        suspend { echo.session.runOn(tape) }.startCoroutine(Continuation(EmptyCoroutineContext) { })
        val old = tape.dial()
        old.open()
        val _ = old.flush(64)
        val _ = old.offer("X".toReadBuffer(), Mark.None)
        clock.advanceTo(Nanos(1))
        val new = tape.dial()
        new.open()
        val _ = new.flush(64)
        val goodbye = old.flush(64)
        assertEquals("4259453b", goodbye.hex, "the old link says BYE; after the new one opened")
        val _ = old.offer("late".toReadBuffer(), Mark.None)
        old.end(End.PeerFinished)
        val ends =
            recorder
                .recording()
                .all
                .map { "${it.fact}" }
                .filter { "LinkEnded" in it || "LinkOpened" in it }
                .map { it.substringAfter("session#1 ").substringBefore(',') }
        assertEquals(listOf("LinkOpened(link=1", "LinkOpened(link=2", "LinkEnded(link=1"), ends)
        val _ = new.offer("abcd".toReadBuffer(), Mark.None)
        assertEquals("61626364", new.flush(64).hex, "the new link lives")
        recorder.release()
    }
}

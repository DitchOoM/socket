@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.WhenFull
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A recording of a session that closed while its dial was pending plays as it was: the replayed close gives the dial up too. */
class ClosedDialReplayTest {
    @Test
    fun aDialGivenUpByACloseReplaysTheSame() {
        val clock = VirtualClock()
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, BufferFactory.managed()) }
        val old = Echoes()
        val session = old.session()
        val run = session.startOn(transport)
        val seq = old.say(session, "nobody will read this")
        assertEquals(0, seq.raw)
        session.close(60.seconds, EndCode.None)
        assertTrue(run.isOver)
        val fresh = Echoes()
        val played = play(recorder.recording(), fresh)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered, "$played")
        assertEquals(1, played.calls.size, "the caller is answered in the replay too")
        played.close()
        recorder.release()
    }
}

/** What a session does between its links, recorded and replayed: a close while its plan waits, and a dial before the plan's time. */
@OptIn(RecordsRealBytes::class)
class BetweenLinksReplayTest {
    private val clock = VirtualClock()
    private val recorder = Recorder(1.MiB, WhenFull.Stop)
    private val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, BufferFactory.managed()) }
    private val later = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1_000)) })

    private fun assertReplays() {
        val played = play(recorder.recording(), Echoes(later))
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered, "$played")
        played.close()
        recorder.release()
    }

    @Test
    fun whatTheAppDidRightAfterAClose_whileThePlanWaited() {
        val old = Echoes(later)
        val session = old.session()
        // The clock's own sleep, which nothing ends early: the session is still waiting when the app goes on after its close.
        var over = 0
        val deaf =
            object : Transport by transport {
                override suspend fun idle(
                    until: Nanos,
                    redial: Redial,
                ) = clock.sleepUntil(until)
            }
        suspend { session.runOn(deaf) }.startCoroutine(Continuation(EmptyCoroutineContext) { over++ })
        transport.open().end(End.PeerFinished)
        session.close(5.seconds, EndCode.None)
        old.say(session, "after the close")
        clock.advance(1_000)
        assertEquals(1, over)
        assertReplays()
    }

    @Test
    fun aDialBeforeThePlansTime() {
        val old = Echoes(later)
        old.session().startOn(transport)
        transport.open().end(End.PeerFinished)
        transport.advance(10)
        transport.redial.dialNow()
        val link = transport.open()
        transport.advance(5)
        link.feed("abcd")
        link.end(End.PeerFinished)
        transport.redial.dialNow()
        transport.advance(1_000_000_000)
        assertEquals(1, transport.waiting)
        transport.refuse(End.PeerFinished)
        assertReplays()
    }
}

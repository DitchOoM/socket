@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.CloseSeen
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.FlushEnded
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.WhenFull
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A close that comes while a link is up and its machine is not reached yet, at each place it can come: the turn that finds it aborts the
 * link, one it comes behind goes on, and the recording says which it was, so the replay does the same.
 */
class CloseBeforeTheMachineReplayTest {
    private val clock = VirtualClock()
    private val recorder = Recorder(1.MiB, WhenFull.Stop)
    private val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, BufferFactory.managed()) }

    private fun Session.closeNow() = close(60.seconds, EndCode.None)

    private fun started(
        session: Session,
        on: Transport,
    ): VirtualRun {
        val run = VirtualRun()
        suspend { session.runOn(on) }.startCoroutine(Continuation(EmptyCoroutineContext) { run.state = RunState.Over(it) })
        return run
    }

    /** What the recording has of the close: for the first turn, and for each later one that saw it or aborted, whether it did either. */
    private fun turns(): List<String> {
        val turns = ArrayList<String>()
        var seen = "unseen"
        for (r in recorder.recording().all) {
            val f = r.fact
            if (f is CloseSeen) seen = "seen"
            if (f is FlushEnded) {
                turns += f.next.fold({ "$seen, went on" }, { "$seen, went on" }, { "$seen, went on" }, { "$seen, aborted" })
                seen = "unseen"
            }
        }
        return turns.take(1) + turns.drop(1).filter { it != "unseen, went on" }
    }

    private fun assertReplays(fresh: Echoes) {
        val played = play(recorder.recording(), fresh)
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered, "$played")
        played.close()
    }

    @AfterTest
    fun release() = recorder.release()

    /** Runs a session under a carrier that waits for the peer's answer before it reaches the machine. */
    private class Handshaking(
        private val to: Transport,
    ) : Transport by to {
        override suspend fun run(session: Driven): Failure =
            to.run(session.under(Carrier { above, wake -> SessionTest.Handshake().carry(above, wake) }))
    }

    @Test
    fun betweenTheOpeningOfTheLinkAndItsFirstTurn() {
        val closing = Echoes().session()
        val closesAsItOpens =
            object : Transport by transport {
                @OptIn(InternalSansIoApi::class)
                override fun link(session: Driven): LinkTurn {
                    val inner = transport.link(session)
                    return object : LinkTurn by inner {
                        override fun up() = closing.closeNow()
                    }
                }
            }
        val run = started(closing, closesAsItOpens)
        assertTrue(transport.open().isEnded, "the link is aborted")
        assertTrue(run.isOver)
        assertReplays(Echoes())
        assertEquals(listOf("seen, aborted"), turns())
    }

    @Test
    fun asTheFirstTurnMakesTheMachine_itIsTheNextTurnsToSee() {
        val session = Echoes(asMade = { it.closeNow() }).session()
        val run = started(session, transport)
        val link = transport.open()
        assertEquals(false, link.isEnded, "the machine was reached: it has until the limit")
        link.end(End.PeerFinished)
        assertTrue(run.isOver)
        assertReplays(Echoes())
        assertEquals(listOf("unseen, went on", "seen, went on"), turns())
    }

    @Test
    fun whileTheProtocolsOwnCarrierWaitsForThePeer() {
        val session = Echoes(runsOn = ::Handshaking).session()
        val run = started(session, transport)
        val link = transport.open()
        session.closeNow()
        assertTrue(link.isEnded, "the link is aborted")
        assertTrue(run.isOver)
        assertReplays(Echoes(runsOn = ::Handshaking))
        assertEquals(listOf("unseen, went on", "seen, aborted"), turns())
    }

    /** The recording is made above a carrier of the transport's: the protocol never heard of this link but that it ended. */
    @Test
    fun whileTheTransportsCarrierWaitsForThePeer() {
        val session = Echoes().session()
        val run = started(session, Handshaking(transport))
        val link = transport.open()
        session.closeNow()
        assertTrue(link.isEnded, "the link is aborted")
        assertTrue(run.isOver)
        assertReplays(Echoes())
        assertEquals(emptyList(), turns())
    }
}

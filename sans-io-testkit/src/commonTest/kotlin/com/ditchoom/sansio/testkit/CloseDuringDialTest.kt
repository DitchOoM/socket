@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Due
import com.ditchoom.sansio.Fallback
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Transport
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A session closed while no link has reached its machine has nobody to say goodbye to: the dial is abandoned and the session ends with
 * `WeFinished` at once, whatever the limit it was given, and every caller is answered.
 */
class CloseDuringDialTest {
    private val clock = VirtualClock()
    private val transport = VirtualTransport(clock)
    private val again = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 50)) })
    private val echoes = Echoes(again)
    private val session = echoes.session()

    /** As [startOn], for a transport that wraps the scripted one. */
    private fun started(on: Transport): VirtualRun {
        val run = VirtualRun()
        suspend { session.runOn(on) }.startCoroutine(Continuation(EmptyCoroutineContext) { run.state = RunState.Over(it) })
        return run
    }

    private fun assertEndsAtOnce(
        run: VirtualRun,
        dials: Int,
    ) {
        val _ = echoes.say(session, "nobody will read this")
        session.close(60.seconds, EndCode.None)
        assertTrue(run.isOver, "the session ended")
        assertSame<Failure>(End.WeFinished, run.closed.last)
        assertEquals(listOf<Any>("ended"), echoes.answers().map { it.answer }, "the caller was answered")
        assertEquals(dials, transport.dials)
        assertEquals(0, transport.waiting, "the dial is gone")
    }

    @Test
    fun whileTheFirstDialIsPending() = assertEndsAtOnce(session.startOn(transport), dials = 1)

    @Test
    fun whileTheDialAfterALostLinkIsPending() {
        val run = session.startOn(transport)
        transport.open().end(End.Lost(LossKind.NetworkGone))
        transport.advance(50)
        assertEquals(1, transport.waiting)
        assertEndsAtOnce(run, dials = 2)
    }

    @Test
    fun whileThePlanWaitsForTheNextDial() {
        val run = session.startOn(transport)
        transport.open().end(End.Lost(LossKind.NetworkGone))
        assertEquals(0, transport.waiting)
        assertEndsAtOnce(run, dials = 1)
    }

    /** A transport that has no [Transport.idle] of its own. */
    private inner class WithDefaultIdle : Transport {
        override val clock: Clock get() = transport.clock
        override val memory: BufferFactory = BufferFactory.managed()

        override suspend fun run(session: Driven): Failure = transport.run(session)
    }

    @Test
    fun whileThePlanWaitsOnATransportThatHearsNothing() {
        val run = started(WithDefaultIdle())
        transport.open().end(End.Lost(LossKind.NetworkGone))
        assertEndsAtOnce(run, dials = 1)
        assertEquals(emptyList(), clock.wakesKept, "the wait for the next dial is dropped")
    }

    /** An operation that closes the session while the lane asks it what to do without a link. */
    private inner class ClosesWhenAsked : Op() {
        var end: String = "not told"

        override fun offline(now: Nanos): Due {
            session.close(60.seconds, EndCode.None)
            return Due.Never
        }

        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) {
            this.end = "$end"
        }

        override fun save(into: CallBuilder) = Unit
    }

    @Test
    fun whileAnOfflinePassRuns_withADialPending() {
        val run = session.startOn(transport)
        val op = ClosesWhenAsked()
        session.reserve(op, { error("full") }, { error("ended") }) { val _ = session.submit(it) }
        assertTrue(run.isOver, "the session ended")
        assertSame<Failure>(End.WeFinished, run.closed.last)
        assertEquals("${End.WeFinished}", op.end)
        assertEquals(0, transport.waiting)
    }

    @Test
    fun whileAnOfflinePassRuns_withThePlanWaiting() {
        val run = session.startOn(transport)
        transport.open().end(End.Lost(LossKind.NetworkGone))
        val op = ClosesWhenAsked()
        session.reserve(op, { error("full") }, { error("ended") }) { val _ = session.submit(it) }
        assertTrue(run.isOver, "the session ended")
        assertSame<Failure>(End.WeFinished, run.closed.last)
        assertEquals("${End.WeFinished}", op.end)
    }

    @Test
    fun onAChainOfTransportsNoFurtherRungIsTried() {
        val second = VirtualTransport(clock)
        val run = started(Fallback.of(transport, second))
        assertEndsAtOnce(run, dials = 1)
        assertEquals(0, second.waiting)
    }

    @Test
    fun whileACarriersHandshakeWaitsForThePeer_theLinkIsAborted() {
        val wrapped =
            object : Transport by transport {
                override suspend fun run(session: Driven): Failure =
                    transport.run(session.under(Carrier { above, wake -> SessionTest.Handshake().carry(above, wake) }))
            }
        val run = started(wrapped)
        val link = transport.open()
        session.close(60.seconds, RawCode(9))
        assertTrue(link.isEnded, "the link is aborted")
        assertTrue(run.isOver, "the session ended")
        assertSame<Failure>(End.WeFinished, run.closed.last)
    }

    @Test
    fun aLinkThatReachedTheMachineStillGetsItsGoodbye() {
        val run = session.startOn(transport)
        val link = transport.open()
        session.close(60.seconds, EndCode.None)
        assertEquals(false, run.isOver, "the link has until the limit")
        assertEquals(false, link.isEnded)
        link.end(End.PeerFinished)
        assertTrue(run.isOver)
        assertSame<Failure>(End.PeerFinished, run.closed.last)
    }

    @Test
    fun aSessionClosedBeforeItRunsDialsNobody() {
        session.close(60.seconds, EndCode.None)
        val run = session.startOn(transport)
        assertTrue(run.isOver)
        assertEquals(0, transport.dials)
    }
}

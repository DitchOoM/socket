package com.ditchoom.sansio.call

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionChanged
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.startOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

class StreamsAndStatesTest {
    /** A machine that says nothing: only the session's states matter here. */
    private class Quiet : com.ditchoom.sansio.MachineFactory {
        override fun machine(
            session: Session,
            link: com.ditchoom.sansio.LinkAttempt,
        ): com.ditchoom.sansio.Machine =
            object : com.ditchoom.sansio.Machine {
                override fun onBytes(
                    input: com.ditchoom.sansio.Inlet,
                    mark: com.ditchoom.sansio.Mark,
                    now: com.ditchoom.sansio.Nanos,
                ): com.ditchoom.sansio.Want = com.ditchoom.sansio.Want.More

                override fun onFlush(
                    out: com.ditchoom.sansio.Outlet,
                    now: com.ditchoom.sansio.Nanos,
                ): com.ditchoom.sansio.Next = com.ditchoom.sansio.Next.Idle

                override fun onEnd(
                    end: Failure,
                    now: com.ditchoom.sansio.Nanos,
                ) = Unit
            }

        override fun verdict(end: Failure): Failure = End.WeFinished
    }

    /** A stream over a list, ending with [end]: how a binding answers the three shapes. */
    private class Listed(
        private val items: ArrayDeque<String>,
        private val end: End,
    ) : ReceiveStream<String> {
        private val flow = MutableStateFlow<StreamState>(StreamState.Open)
        override val state: StateFlow<StreamState> get() = flow

        override suspend fun receiveEach(each: FlowCollector<String>): End {
            while (items.isNotEmpty()) each.emit(items.removeFirst())
            flow.value = StreamState.Ended(end)
            return end
        }

        override suspend fun <R> receive(block: suspend (String) -> R): Outcome<R> {
            val next = items.removeFirstOrNull()
            if (next == null) {
                flow.value = StreamState.Ended(end)
                return Outcome.failed(end)
            }
            return Outcome.ok(block(next))
        }
    }

    @Test
    fun aStreamEndsWithItsEndAndNeverThrowsIt() {
        val reset = End.PeerReset(RawCode(7))
        val seen = ArrayList<String>()
        val s = Listed(ArrayDeque(listOf("a", "b")), reset)
        assertSame(reset, Started { s.receiveEach { seen += it } }.value)
        assertEquals(listOf("a", "b"), seen)
        assertIs<StreamState.Ended>(s.state.value)
    }

    @Test
    fun receiveAnswersTheBlocksResultOrTheEnd() {
        val s = Listed(ArrayDeque(listOf("abc")), End.WeFinished)
        val first = Started { s.receive { it.length } }.value
        assertEquals(3, first.fold({ it }, { error("$it") }))
        val second = Started { s.receive { it.length } }.value
        assertSame<Any>(End.WeFinished, second.fold({ error("$it") }, { it }))
    }

    @Test
    fun aSendIsTakenOrNotInOneOfThreeWays() {
        fun describe(sent: Outcome<Unit>): String =
            sent.fold(
                ok = { "taken" },
                no = { why ->
                    when (why) {
                        is Unavailable -> "later"
                        is Rejected -> "never"
                        is End -> "ended $why"
                    }
                },
            )
        assertEquals("taken", describe(Outcome.Ok))
        assertEquals("later", describe(Outcome.failed(EchoUnavailable.Busy)))
        assertEquals("never", describe(Outcome.failed(EchoRejected.TooLarge)))
        assertEquals("ended Failure/End/ByUs/WeFinished", describe(Outcome.failed(End.WeFinished)))
    }

    @Test
    fun resumeIsFromTheStartOrFromAToken() {
        val token =
            ResumeToken(
                com.ditchoom.buffer.BufferFactory.managed().allocate(2.bytes).also {
                    it.writeByte(1)
                    it.writeByte(2)
                    it.resetForRead()
                },
            )
        val from = Resume.From(token, kotlin.time.Duration.ZERO)
        val resume: Resume = from
        val text =
            when (resume) {
                Resume.FromStart -> "start"
                is Resume.From -> "from ${resume.token.bytes.remaining()}"
            }
        assertEquals("from 2", text)
    }

    @Test
    fun sessionStatesFollowsASessionAsAStateFlow() {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock)
        val states = SessionStates()
        assertSame(SessionState.Idle, states.state.value)
        // Synchronous by the session, whatever the drain does.
        val session = Session(Quiet(), Limits.Default, Reconnect.Never, Observer.None, DrainStart { it.drain() }, states)
        session.startOn(transport)
        assertIs<SessionState.Connecting>(states.state.value)
        transport.open()
        assertIs<SessionState.Live>(states.state.value)
        transport.link.end(End.Lost(LossKind.Other))
        assertIs<SessionState.Closed>(states.state.value)
    }

    @Test
    fun sessionStatesIsNeverBehindTheSession_evenWhenTheObserverLaneIsNotDrained() {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock)
        val states = SessionStates()
        // A stepped drain: nothing is delivered until the test steps it, as a busy Dispatchers.Default would.
        val session = Session(Quiet(), Limits.Default, Reconnect.Never, Observer.None, DrainStart { }, states)
        session.startOn(transport)
        assertIs<SessionState.Connecting>(states.state.value)
        transport.open()
        assertIs<SessionState.Live>(states.state.value)
        transport.link.end(End.Lost(LossKind.Other))
        assertIs<SessionState.Closed>(states.state.value)
    }

    @Test
    fun anObservedSessionIsToldOffItsLane_inOrder() =
        runTest {
            val clock = VirtualClock()
            val transport = VirtualTransport(clock)
            val states = SessionStates()
            val seen = Channel<SessionState>(Channel.UNLIMITED)
            val session =
                Session(Quiet(), Limits.Default, Reconnect.Never, states, Observer { if (it is SessionChanged) seen.trySend(it.state) })
            session.startOn(transport)
            transport.open()
            transport.link.end(End.Lost(LossKind.Other))
            withContext(Dispatchers.Default) {
                withTimeout(10.seconds) {
                    assertIs<SessionState.Connecting>(seen.receive())
                    assertIs<SessionState.Live>(seen.receive())
                    assertIs<SessionState.Closed>(seen.receive())
                    states.state.first { it is SessionState.Closed }
                }
            }
        }
}

package com.ditchoom.sansio.call

import com.ditchoom.buffer.managed
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.startOn
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class StreamsAndStatesTest {
    /** A machine that says nothing: only the session's states matter here. */
    private class Quiet : com.ditchoom.sansio.MachineFactory<Unit> {
        override fun machine(
            session: Session<Unit>,
            link: com.ditchoom.sansio.LinkAttempt<Unit>,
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
                    end: End<*>,
                    now: com.ditchoom.sansio.Nanos,
                ) = Unit
            }

        override fun verdict(end: End<*>): End<Unit> = End.ByUs.Finished
    }

    /** A stream over a list, ending with [end]: how a binding answers the three shapes. */
    private class Listed(
        private val items: ArrayDeque<String>,
        private val end: End<Int>,
    ) : ReceiveStream<String, Int> {
        private val flow = MutableStateFlow<StreamState<Int>>(StreamState.Open)
        override val state: StateFlow<StreamState<Int>> get() = flow

        override suspend fun receiveEach(each: FlowCollector<String>): End<Int> {
            while (items.isNotEmpty()) each.emit(items.removeFirst())
            flow.value = StreamState.Ended(end)
            return end
        }

        override suspend fun <R> receive(block: suspend (String) -> R): Received<R, Int> {
            val next = items.removeFirstOrNull()
            if (next == null) {
                flow.value = StreamState.Ended(end)
                return Received.Ended(end)
            }
            return Received.Value(block(next))
        }
    }

    @Test
    fun aStreamEndsWithItsEndAndNeverThrowsIt() {
        val reset = End.ByPeer.Reset(7, com.ditchoom.sansio.PeerReason.None)
        val seen = ArrayList<String>()
        val s = Listed(ArrayDeque(listOf("a", "b")), reset)
        assertSame(reset, Started { s.receiveEach { seen += it } }.value)
        assertEquals(listOf("a", "b"), seen)
        assertIs<StreamState.Ended<Int>>(s.state.value)
    }

    @Test
    fun receiveAnswersTheBlocksResultOrTheEnd() {
        val s = Listed(ArrayDeque(listOf("abc")), End.ByUs.Finished)
        val first = Started { s.receive { it.length } }.value
        assertEquals(3, (first as Received.Value).value)
        val second = Started { s.receive { it.length } }.value
        assertSame(End.ByUs.Finished, (second as Received.Ended).end)
    }

    @Test
    fun aSendIsTakenOrNotSentInOneOfThreeWays() {
        fun describe(sent: Sent<Int>): String =
            when (sent) {
                Sent.Taken -> "taken"
                is Sent.NotSent.Later -> "later ${sent.failure.kind}"
                is Sent.NotSent.Never -> "never ${sent.failure.kind}"
                is Sent.NotSent.Ended -> "ended ${sent.end}"
            }
        assertEquals("taken", describe(Sent.Taken))
        assertEquals("later Busy", describe(Sent.NotSent.Later(EchoFailure.Busy())))
        assertEquals("never LimitExceeded", describe(Sent.NotSent.Never(EchoFailure.TooLarge())))
        assertEquals("ended End.ByUs.Finished", describe(Sent.NotSent.Ended(End.ByUs.Finished)))
        val later: Failure.Unavailable = EchoFailure.NotProcessed()
        assertEquals(FailureKind.NotProcessed, later.kind)
    }

    @Test
    fun resumeIsFromTheStartOrFromAToken() {
        val token =
            ResumeToken(
                com.ditchoom.buffer.BufferFactory.managed().allocate(2).also {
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
        val session = Session(Quiet(), Limits.Default, Reconnect.Never, states)
        session.startOn(transport)
        assertIs<SessionState.Connecting>(states.state.value)
        transport.open()
        assertIs<SessionState.Live>(states.state.value)
        transport.link.end(End.Failed.Link.Lost(EndDetail.None))
        assertIs<SessionState.Closed>(states.state.value)
    }
}

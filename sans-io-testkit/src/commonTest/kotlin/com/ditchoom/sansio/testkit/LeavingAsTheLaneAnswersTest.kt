@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.QueuedCancel
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.WhenFull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A caller leaves while the lane is inside the very call that ends its place, and is in time: the lane had not come that far. The
 * recording has the leaving after that call began, and the replay, whose lane calls run through at once, has the caller leave before it.
 */
class LeavingAsTheLaneAnswersTest {
    /** Answers every question when a byte arrives, and those still open when its link ends. [before] runs as the lane is about to. */
    private class Answering(
        private val before: Before = Before.Nothing,
    ) : Protocol("answering/1"),
        ProtocolSession {
        private val open = ArrayList<Reply<Long>>()

        override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain
        override val reconnect: Reconnect =
            Reconnect.with(
                ReconnectDecide { _, _, _ ->
                    before.run(At.Decision)
                    ReconnectDecision.GiveUp
                },
            )

        override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = this

        override fun verdict(end: Failure): Failure = end

        override fun replay(
            call: CallParts,
            reply: Reply<Any>,
        ): Op = Question(this, reply::ok)

        private fun answerAll() {
            for (reply in open) reply.ok(1).let { }
            open.clear()
        }

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            object : Machine {
                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want {
                    input.bytes.position(input.bytes.limit())
                    before.run(At.Read)
                    answerAll()
                    return Want.More
                }

                private var asksSeen = 0

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next {
                    before.run(if (asksSeen < open.size) At.TurnThatTook else At.LaterTurn)
                    asksSeen = open.size
                    return Next.Idle
                }

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) {
                    before.run(At.LinkEnd)
                    answerAll()
                }
            }

        @OptIn(InternalSansIoApi::class)
        class Question(
            private val on: Answering,
            private val answer: (Long) -> Settle,
        ) : Op(),
            Reply<Long> {
            override fun run(now: Nanos) {
                on.open += this
            }

            override fun ok(value: Long): Settle = answer(value)

            override fun failed(why: Failure): Settle = Settle.AlreadySettled

            override fun settled(outcome: OpResult) = Unit

            override fun ended(end: Failure) = Unit

            override fun save(into: CallBuilder) {
                into.kind("question")
            }
        }
    }

    /** Where the lane is. */
    private enum class At { TurnThatTook, LaterTurn, Read, LinkEnd, Decision }

    private sealed interface Before {
        fun run(at: At)

        object Nothing : Before {
            override fun run(at: At) = Unit
        }

        class Here(
            private val here: At,
            private val block: () -> Unit,
        ) : Before {
            override fun run(at: At) {
                if (at == here) block()
            }
        }
    }

    private val clock = VirtualClock()
    private val recorder = Recorder(1.MiB, WhenFull.Stop)
    private val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, BufferFactory.managed()) }

    @AfterTest
    fun release() = recorder.release()

    private fun Session.place(): Seq {
        var place = Seq(-1)
        val question = Answering.Question(old) { settle(place, OpResult(it)) }
        reserve(question, { error("full") }, { error("ended") }) { place = it }
        return place
    }

    private lateinit var old: Answering

    /**
     * Records a session with one place, of which [then] makes what it is before the link brings [feeds] and ends; [leave] runs once, the
     * first time the lane is [at]. Then plays it.
     */
    private fun assertReplays(
        at: At,
        feeds: String,
        then: Session.(Seq) -> Unit,
        leave: Session.(Seq) -> Unit,
    ) {
        lateinit var session: Session
        var place = Seq(-1)
        var hasLeft = false
        old =
            Answering(
                Before.Here(at) {
                    if (!hasLeft && place.raw >= 0) {
                        hasLeft = true
                        session.leave(place)
                    }
                },
            )
        session = Session(old, Replaying.Off)
        val run = session.startOn(transport)
        val link = transport.open()
        place = session.place()
        session.then(place)
        if (feeds.isNotEmpty()) link.feed(feeds)
        link.end(End.PeerFinished)
        assertTrue(run.isOver)
        assertTrue(hasLeft, "the caller left")
        val played = play(recorder.recording(), Answering())
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered, "$played")
        played.close()
    }

    private fun Session.asks(place: Seq) = assertEquals(Submit.Queued, submit(place))

    private fun Session.leaves(place: Seq) = assertEquals(Settle.Settled, abandon(place))

    private fun Session.takesBack(place: Seq) = assertEquals(QueuedCancel.Cancelled, cancelQueued(place))

    @Test
    fun whileTheTurnThatTookItRuns() = assertReplays(At.TurnThatTook, "a", { asks(it) }) { leaves(it) }

    @Test
    fun whileALaterTurnRuns() =
        assertReplays(
            At.LaterTurn,
            "",
            {
                asks(it)
                laneWake.wake()
            },
        ) { leaves(it) }

    @Test
    fun whileTheReadThatAnswersItRuns() = assertReplays(At.Read, "a", { asks(it) }) { leaves(it) }

    @Test
    fun whileTheEndOfTheLinkAnswersIt() = assertReplays(At.LinkEnd, "", { asks(it) }) { leaves(it) }

    @Test
    fun aPlaceNotSubmitted_betweenTheLastDialAndTheSessionsEnd() = assertReplays(At.Decision, "", { }) { leaves(it) }

    @Test
    fun aPlaceNotSubmitted_takenBackBetweenTheLastDialAndTheSessionsEnd() = assertReplays(At.Decision, "", { }) { takesBack(it) }

    @Test
    fun aPlaceTakenAndLeft_betweenTheLastDialAndTheSessionsEnd() = assertReplays(At.Decision, "", { asks(it) }) { leaves(place()) }

    @Test
    fun aCallMadeAndTakenBack_betweenTheLastDialAndTheSessionsEnd() =
        assertReplays(At.Decision, "", { asks(it) }) { takesBack(place().also { late -> asks(late) }) }
}

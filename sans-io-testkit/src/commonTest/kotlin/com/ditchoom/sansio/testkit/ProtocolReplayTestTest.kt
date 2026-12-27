@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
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
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A line protocol: the app asks a text, the machine writes it as a line, and the peer's next line is the answer. */
private class LineProtocol(
    private val saves: Saves = Saves.Everything,
) : Protocol("lines/1") {
    /** What a call keeps of itself when it is recorded. */
    enum class Saves { Everything, NothingOfTheText }

    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = LineSession(saves)
}

private class LineSession(
    private val saves: LineProtocol.Saves,
) : ProtocolSession {
    lateinit var machine: LineMachine

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = LineMachine().also { machine = it }

    override fun verdict(end: Failure): Failure = end

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op = Ask(this, call.textOf(0), reply)

    /** The one call of the protocol, whether the app made it or a replay repeats it. */
    class Ask(
        private val session: LineSession,
        private val text: String,
        private val reply: Reply<Any>,
    ) : Op() {
        override fun run(now: Nanos) = session.machine.ask(text, reply)

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) {
            val _ = reply.failed(end)
        }

        override fun save(into: CallBuilder) {
            val _ = into.kind("ask").text(if (session.saves == LineProtocol.Saves.Everything) text else "?")
        }
    }
}

private class LineMachine : Machine {
    private val toSend = ArrayDeque<String>()
    private val waiting = ArrayDeque<Reply<Any>>()

    fun ask(
        text: String,
        reply: Reply<Any>,
    ) {
        toSend += "$text\n"
        waiting += reply
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        while (toSend.isNotEmpty() && out.buffer().remaining() >= toSend.first().length) {
            out.buffer().writeText(toSend.removeFirst())
            out.cut(Mark.EndOfMessage)
        }
        return Next.Idle
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        while (true) {
            val length = input.bytes.indexOf('\n'.code.toByte())
            if (length < 0) return Want.More
            val line = input.bytes.readText(length)
            input.bytes.readByte()
            val _ = waiting.removeFirstOrNull()?.ok(line)
        }
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

/** The app side of [LineProtocol]: asks, and is told by the same kind of reply the replay uses. */
private class LineApp(
    private val conversation: Conversation,
    protocol: Protocol,
) {
    private val inner: ProtocolSession = protocol.newSession { }
    val session = Session(inner, Replaying.of(conversation.recorder, conversation.transport.clock, BufferFactory.managed()))
    val answers = ArrayList<Any>()

    fun ask(text: String) {
        @OptIn(InternalSansIoApi::class)
        val reply =
            object : Reply<Any> {
                var seq = Seq(-1)

                override fun ok(value: Any): Settle {
                    answers += value
                    return session.settle(seq, OpResult(0))
                }

                override fun failed(why: Failure): Settle {
                    answers += why
                    return session.settle(seq, OpResult(0))
                }
            }
        val op = LineSession.Ask(inner as LineSession, text, reply)
        session.reserve(op, { error("full") }, { error("ended") }) { reply.seq = it }
        val _ = session.submit(reply.seq)
    }
}

class ProtocolReplayTestTest {
    @Test
    fun aConversationIsPlayedWholeAndCutInTwoAtEveryPlace() {
        val protocol = LineProtocol()
        val played =
            protocolReplayTest(protocol) {
                val app = LineApp(this, protocol)
                app.ask("before the link")
                app { val _ = app.session.runOn(transport) }
                connect()
                app.ask("one")
                peerSends("first\nsecond\n")
                app.ask("two")
                peerSends("third\n")
                assertEquals(listOf<Any>("first", "second", "third"), app.answers)
            }
        // The peer sent 19 bytes: the whole recording, and one with the cut in each of the 18 places inside.
        assertEquals(19, played)
    }

    @Test
    fun aCallThatForgetsWhatItWasIsFoundByThePlayBack() {
        val protocol = LineProtocol(LineProtocol.Saves.NothingOfTheText)
        val failure =
            assertFailsWith<AssertionError> {
                protocolReplayTest(protocol) {
                    val app = LineApp(this, protocol)
                    app { val _ = app.session.runOn(transport) }
                    connect()
                    app.ask("hello")
                    peerSends("hi\n")
                }
            }
        assertTrue("did not follow the recording" in failure.message.orEmpty(), failure.message)
    }
}

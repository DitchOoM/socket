@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.WhenFull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a protocol adds to its own recording: it hides its secrets, sent and received; it tells what other threads made its lane do and
 * hears it again in a replay; and a message handled after its link was gone is no difference.
 */
class OwnRecordingTest {
    /**
     * A protocol that signs in with a password, reads a key of eight bytes after `K`, gives each other byte a place in its ring, and
     * writes `volume N` when the app turned the volume, which its lane only looks at.
     */
    private class Knob(
        private val password: String,
        private val replaying: Replaying = Replaying.Off,
        private val runsOn: (Transport) -> Transport = { it },
        private val hides: Boolean = true,
    ) : Protocol("knob/1"),
        ProtocolSession {
        lateinit var ring: OrderedRing
        lateinit var session: Session
        private val turned = AtomicReference("")
        var keys = 0

        override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

        override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = this

        override fun transport(to: Transport): Transport = runsOn(to)

        fun turn(to: String) {
            turned.store(to)
            session.laneWake.wake()
        }

        override fun told(event: CallParts) {
            assertEquals("knob/volume", event.kind)
            turned.store(event.number(0).toString())
        }

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine {
            this.session = session
            if (!::ring.isInitialized) ring = OrderedRing(8, session.laneWake)
            return On()
        }

        private inner class On : Machine {
            private var signedIn = false

            override fun onBytes(
                input: Inlet,
                mark: Mark,
                now: Nanos,
            ): Want {
                val b = input.bytes
                while (b.remaining() > 0) {
                    if (b[b.position()] == 'K'.code.toByte()) {
                        if (b.remaining() < 1 + KEY) return Want.atLeast((1 + KEY).bytes)
                        if (hides) input.readSecret(b.position() + 1, b.position() + 1 + KEY)
                        assertEquals(1 + KEY, b.readText(1 + KEY).length)
                        keys++
                    } else {
                        b.position(b.position() + 1)
                        ring.reserve(0, now, { error("full") }) { }
                    }
                }
                return Want.More
            }

            override fun onFlush(
                out: Outlet,
                now: Nanos,
            ): Next {
                if (!signedIn) {
                    signedIn = true
                    out.buffer().writeText("user:")
                    val from = out.buffer().position()
                    out.buffer().writeText(password)
                    if (hides) out.wroteSecret(from, out.buffer().position())
                    out.buffer().writeText(";")
                    out.cut(Mark.EndOfMessage)
                }
                val volume = turned.exchange("")
                if (volume.isNotEmpty()) {
                    val kept = replaying
                    if (kept is Replaying.On) kept.lane(session.driven.at, "knob").tell("volume", volume.toLong())
                    out.buffer().writeText("volume $volume;")
                    out.cut(Mark.EndOfMessage)
                }
                ring.retire { _, _ ->
                    out.buffer().writeText("ok;")
                    out.cut(Mark.EndOfMessage)
                }
                return Next.Idle
            }

            override fun onEnd(
                end: Failure,
                now: Nanos,
            ) {
                ring.reset { _, _ -> }
            }
        }

        override fun verdict(end: Failure): Failure = end

        override fun replay(
            call: CallParts,
            reply: Reply<Any>,
        ): Op = error("no calls")
    }

    private val clock = VirtualClock()

    private fun recorded(
        password: String,
        key: String,
        sent: SentBytes,
        hides: Boolean = true,
    ): Recorder<com.ditchoom.sansio.FromStart> {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, BufferFactory.managed(), sent) }
        val knob = Knob(password, hides = hides)
        Session(knob, Replaying.Off).startOn(transport)
        val link = transport.open()
        assertTrue("user:$password;" in link.written(), "what is sent is not changed")
        link.feed("aK" + key.take(3))
        link.feed(key.drop(3) + "b")
        assertEquals(1, knob.keys)
        link.end(End.PeerFinished)
        return recorder
    }

    @Test
    fun secretsSentAndReceivedLeaveNoTrace_alsoNotInAChecksum() {
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            assertNoSecretsRecorded("knob/1", listOf("hunter22", "sesame77"), listOf("9f3kd0aa", "qwertz01")) {
                recorded(it[0], it[1], sent)
            }
        }
    }

    @Test
    fun theCheckSeesAProtocolThatForgets() {
        val kept =
            assertFailsWith<SecretsRecorded> {
                assertNoSecretsRecorded("knob/1", listOf("hunter22", "sesame77"), listOf("9f3kd0aa", "qwertz01")) {
                    recorded(it[0], it[1], SentBytes.Keep, hides = false)
                }
            }
        assertEquals(
            setOf(0, 1),
            kept.traces
                .filterIsInstance<SecretTrace.Found>()
                .map { it.index }
                .toSet(),
        )
        // Only a checksum of the password is in this one: nothing is found, but the file depends on it.
        val summed =
            assertFailsWith<SecretsRecorded> {
                assertNoSecretsRecorded("knob/1", listOf("hunter22"), listOf("9f3kd0aa")) {
                    recorded(it[0], "sesame77", SentBytes.Checksum, hides = false)
                }
            }
        assertIs<SecretTrace.Depends>(summed.traces.single())
    }

    @Test
    fun aRecordingWithHiddenSecretsReplaysTheSame_withAnyPasswordOfThatLength() {
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            val recorder = recorded("hunter22", "sesame77", sent)
            val played = play(recorder.recording(), Knob("xxxxxxxx"))
            assertEquals(ReplayResult.Same, played.result, "$played")
            played.close()
            recorder.release()
        }
    }

    @Test
    fun whatAnotherThreadMadeTheLaneDoIsToldAgain() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val replaying = Replaying.of(recorder, clock, BufferFactory.managed())
        val transport = VirtualTransport(clock).also { it.replaying = replaying }
        val knob = Knob("p", replaying)
        Session(knob, Replaying.Off).startOn(transport)
        val link = transport.open()
        link.written()
        transport.advance(5)
        knob.turn("7")
        assertEquals("volume 7;", link.written().replace("|EndOfMessage|", ""))
        link.end(End.PeerFinished)
        val played = play(recorder.recording(), Knob("p"))
        assertEquals(ReplayResult.Same, played.result, "$played")
        assertEquals(played.inputs, played.delivered)
        played.close()
        recorder.release()
    }

    @Test
    fun aMessageHandledAfterItsLinkWasGoneIsNoDifference() {
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val transport = VirtualTransport(clock).also { it.replaying = Replaying.of(recorder, clock, BufferFactory.managed()) }
        val knob = Knob("p")
        Session(knob, Replaying.Off).startOn(transport)
        val link = transport.open()
        link.feed("ab")
        assertEquals(Settle.Settled, knob.ring.settle(Seq(0), Settlement.Done))
        link.end(End.PeerFinished)
        assertEquals(Settle.Superseded, knob.ring.settle(Seq(1), Settlement.Done))
        val played = play(recorder.recording(), Knob("p"))
        assertEquals(ReplayResult.Same, played.result, "$played")
        played.close()
        recorder.release()
    }

    /** One dial, two links in a row. */
    private class TwoInARow(
        private val to: Transport,
    ) : Transport by to {
        override suspend fun run(session: Driven): Failure {
            val _ = to.run(session.attempt())
            return to.run(session.attempt())
        }
    }

    @Test
    fun aCloseGivesUpTheSecondLinkOfADialToo() {
        for (closedFirst in listOf(false, true)) {
            val transport = VirtualTransport(clock)
            val knob = Knob("p", runsOn = ::TwoInARow)
            val session = Session(knob, Replaying.Off)
            var over = 0
            suspend { session.runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { over++ })
            val link = transport.open()
            if (closedFirst) session.close(5.seconds, EndCode.None)
            link.end(End.PeerFinished)
            if (!closedFirst) {
                assertEquals(1, transport.waiting, "the second link is dialled")
                session.close(5.seconds, EndCode.None)
            }
            assertEquals(1, over, "the session is over, closed first: $closedFirst")
            assertEquals(0, transport.waiting)
        }
    }

    private companion object {
        const val KEY = 8
    }
}

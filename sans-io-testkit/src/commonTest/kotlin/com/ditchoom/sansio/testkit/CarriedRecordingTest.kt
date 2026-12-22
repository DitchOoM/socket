@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.WhenFull
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A recording of a session under a carrier holds what the protocol read and wrote, not what the carrier made of it: a carrier masks bytes
 * with a mask that stands next to them, and has a handshake with a token of its own.
 */
class CarriedRecordingTest {
    /** Signs in with [password] on each link and answers each byte. */
    private class SignIn(
        private val password: String,
    ) : Protocol("sign-in/1"),
        ProtocolSession {
        override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain
        override val reconnect: Reconnect = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1)) }

        override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = this

        override fun verdict(end: Failure): Failure = end

        override fun replay(
            call: CallParts,
            reply: Reply<Any>,
        ): Op = error("no calls")

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            object : Machine {
                private var said = false
                private var owed = 0

                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want {
                    owed += input.bytes.remaining()
                    input.bytes.position(input.bytes.limit())
                    return Want.More
                }

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next {
                    val w = out.buffer()
                    if (!said) {
                        said = true
                        val from = w.position()
                        w.writeText(password)
                        out.wroteSecret(from, w.position())
                    }
                    while (owed > 0) {
                        owed--
                        w.writeText("ok;")
                    }
                    return Next.Idle
                }

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) = Unit
            }
    }

    /** Says `HELLO` and [token], opens on `Y` and is refused by any other answer; then each flush of [above] goes behind the mask it is xored with. */
    private class Masking(
        private val above: Machine,
        private val token: String,
    ) : Machine {
        private enum class Phase { Start, Asked, Open, Refused }

        private var phase = Phase.Start
        private var mask = 0
        private val scratch = BufferFactory.managed().allocate(256.bytes)

        private val masked =
            object : Outlet {
                override fun buffer() = scratch

                override fun cut(mark: Mark) = Unit

                override fun link(
                    body: ByteSegments,
                    mark: Mark,
                ): Put = Put.Full
            }

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            if (phase == Phase.Asked && input.bytes.remaining() > 0) {
                val answer = input.bytes.readByte()
                phase = if (answer == 'Y'.code.toByte()) Phase.Open else Phase.Refused
            }
            if (phase != Phase.Open || input.bytes.remaining() == 0) return Want.More
            return above.onBytes(input, mark, now)
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            when (phase) {
                Phase.Start -> {
                    out.buffer().writeText("HELLO $token;")
                    phase = Phase.Asked
                }
                Phase.Asked -> Unit
                Phase.Refused -> return Next.abort(EndCode.None)
                Phase.Open -> {
                    scratch.resetForWrite()
                    val next = above.onFlush(masked, now)
                    val w = out.buffer()
                    if (scratch.position() > 0) w.writeByte((++mask).toByte())
                    for (i in 0 until scratch.position()) w.writeByte((scratch[i].toInt() xor mask).toByte())
                    return next
                }
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = above.onEnd(end, now)
    }

    /** One link for each of [answers]: refused, or open and lost after two bytes. The last one stays. */
    private fun recorded(
        s: List<String>,
        sent: SentBytes,
        answers: String,
    ): Recorder<FromStart> {
        val clock = VirtualClock()
        val transport = VirtualTransport(clock)
        val recorder = Recorder(1.MiB, WhenFull.Stop)
        val session = Session(SignIn(s[0]), Replaying.of(recorder, clock, BufferFactory.managed(), sent))
        val over =
            object : Transport by transport {
                override suspend fun run(session: Driven): Failure =
                    transport.run(session.under(Carrier { above, _ -> Masking(above, s[1]) }))
            }
        val run: suspend () -> Unit = { val _ = session.runOn(over) }
        run.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
        for (answer in answers) {
            val link = transport.open()
            assertEquals("HELLO ${s[1]};", link.written())
            link.feed("${answer}ab")
            if (answer == 'Y') link.lose()
            transport.advance(1)
        }
        assertEquals(1, transport.waiting, "it dials again")
        return recorder
    }

    private val secrets = listOf("correct horse", "token-of-the-handshake")
    private val others = secrets.map { it.reversed() }

    @Test
    fun neitherTheMaskNorTheHandshakeGivesASecretAway() {
        for (sent in listOf(SentBytes.Keep, SentBytes.Checksum)) {
            assertNoSecretsRecorded("sign-in/1", secrets, others) { recorded(it, sent, "YNYNNY") }
        }
    }

    @Test
    fun theProtocolAlonePlaysItAlsoWhenAHandshakeWasRefused() {
        for (answers in listOf("Y", "YY", "NY", "YNNY", "N")) {
            val recorder = recorded(secrets, SentBytes.Keep, answers)
            val played = play(recorder.recording(), SignIn("x".repeat(secrets[0].length)))
            val result = played.result
            val waits = result is ReplayResult.Stuck && "the session dialled again" in result.why
            assertEquals(true, result == ReplayResult.Same || waits, "$answers: $played")
            assertEquals(played.inputs, played.delivered, "$answers: $played")
            played.close()
            recorder.release()
        }
    }
}

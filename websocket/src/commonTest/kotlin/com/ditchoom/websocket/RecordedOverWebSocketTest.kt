@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.BytesSent
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.FieldName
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
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.sansio.testkit.assertNoSecretsRecorded
import com.ditchoom.sansio.testkit.play
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import com.ditchoom.sansio.Recorder as Recording

/**
 * A recording of a protocol over WebSocket, as MQTT is: it is made to be sent to somebody, so neither the password in a masked frame, nor
 * the one in the handshake, nor what the server said back may be read out of it. It is played by the protocol alone.
 */
class RecordedOverWebSocketTest {
    /** A client that signs in as MQTT does: a packet with a password, and an answer with a secret of the server's. */
    private class SignIn(
        private val password: String,
    ) : Machine {
        private var said = false
        var answered = 0

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            if (b.remaining() < ANSWER) return Want.atLeast(ANSWER.bytes)
            input.readSecret(b.position() + 2, b.position() + ANSWER)
            b.position(b.position() + ANSWER)
            answered++
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            val w = out.buffer()
            if (said || w.remaining() < 2 + password.length) return Next.Idle
            said = true
            w.writeByte(0x10)
            w.writeByte(password.length.toByte())
            val from = w.position()
            for (c in password) w.writeByte(c.code.toByte())
            out.wroteSecret(from, w.position())
            out.cut(Mark.EndOfMessage)
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class SignInSession(
        password: String,
    ) : ProtocolSession {
        val machine = SignIn(password)
        override val reconnect: Reconnect get() = Reconnect.Never

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = machine

        override fun verdict(end: Failure): Failure = end

        override fun replay(
            call: CallParts,
            reply: Reply<Any>,
        ): Op = throw UnexpectedMessage()
    }

    private class SignInProtocol : Protocol("sign-in/1") {
        override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

        override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = SignInSession("x".repeat(PASSWORD.length))
    }

    /** The password sent, one in the handshake's Authorization, and what the server answered with; [cut] is the size of its pieces. */
    private fun recorded(
        s: List<String>,
        sent: SentBytes,
        request: WsRequest,
        cut: Int,
    ): Recording<FromStart> {
        val transport = VirtualTransport(VirtualClock())
        val recorder = Recording(1.MiB, WhenFull.Stop)
        val signIn = SignInSession(s[0])
        val session = Session(signIn, Replaying.of(recorder, transport.clock, BufferFactory.managed(), sent))
        val over = WebSocket.over(transport, request.withField(FieldName("authorization"), s[1]))
        CoroutineScope(Dispatchers.Unconfined).launch { val _ = session.runOn(over) }
        val link = transport.open()
        val extensions = if (request.compression is WsCompression.Off) "" else "Sec-WebSocket-Extensions: permessage-deflate\r\n"
        link.feed(switching(link.written(), "Sec-WebSocket-Protocol: mqtt\r\nSet-Cookie: ${s[2]}\r\n$extensions"))
        link.room(1 shl 16)
        link.flush()
        val answer = serverFrame(2, byteArrayOf(0x20, 0) + s[2].encodeToByteArray())
        for (at in answer.indices step cut) link.feed(answer.copyOfRange(at, minOf(answer.size, at + cut)).buffer())
        assertEquals(1, signIn.machine.answered)
        link.lose()
        return recorder
    }

    private fun request() = WsRequest("broker.example.com", "/mqtt").withSubprotocol(Subprotocol.Mqtt).withBoundary(WsBoundary.AtMark)

    /** Everything the recording has of what was sent, each byte taken back through the mask of the frame it is in. */
    private fun readable(recorder: Recording<FromStart>): String {
        val all = BufferFactory.managed().allocate(65_536.bytes)
        for (r in recorder.recording().all) (r.fact as? BytesSent)?.writeTo(all)
        all.resetForRead()
        val bytes = all.toBytes()
        val head = bytes.decodeToString().indexOf("\r\n\r\n")
        val plain = bytes.decodeToString()
        if (head < 0) return plain
        return plain + parseClientFrames(bytes.copyOfRange(head + 4, bytes.size)).joinToString("") { it.payload.decodeToString() }
    }

    @Test
    fun theMaskInARecordedFrameDoesNotGiveThePasswordAway() {
        val recorder = recorded(SECRETS, SentBytes.Keep, request(), 4096)
        val readable = readable(recorder)
        assertFalse(PASSWORD in readable, "the password, read back through the mask that is in the frame: $readable")
        assertFalse(SECRETS[1] in readable, "the handshake's Authorization: $readable")
        recorder.release()
    }

    @Test
    fun nothingInTheRecordingDependsOnTheSecretsWhateverIsBetween() {
        val requests = listOf(request(), request().withCompression(PerMessageDeflate.Default))
        for (request in requests) {
            for (sent in listOf(SentBytes.Keep, SentBytes.Checksum)) {
                for (cut in listOf(1, 5, 4096)) {
                    assertNoSecretsRecorded("sign-in/1", SECRETS, OTHERS) { recorded(it, sent, request, cut) }
                }
            }
        }
    }

    @Test
    fun theProtocolAlonePlaysTheRecording() {
        for (cut in listOf(1, 5, 4096)) {
            val recorder = recorded(SECRETS, SentBytes.Keep, request(), cut)
            val played = play(recorder.recording(), SignInProtocol())
            assertEquals(ReplayResult.Same, played.result, "$played")
            played.close()
            recorder.release()
        }
    }

    private companion object {
        const val PASSWORD = "correct horse"
        val SECRETS = listOf(PASSWORD, "Basic YWRhOnNlY3JldA==", "server-proof-1234")
        val OTHERS = SECRETS.map { it.reversed() }
        val ANSWER = 2 + SECRETS[2].length
    }
}

package com.ditchoom.webtransport

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
import com.ditchoom.http.h3.webtransport.WebTransportStream
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.ByteStream
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.End
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.http.h3.webtransport.WebTransportSession as ServerSession
import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort

/** PeerFinished is the peer's FIN read; a stream the session's end cut answers the session's end. */
class NativeWebTransportStreamCutTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig(certChainPath = certPath("cert.crt"), privKeyPath = certPath("cert.key"))
    private val client = Http3WebTransportConfig(quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped))
    private val sessions = SessionOwner()

    @AfterTest
    fun endSessions() = recordedBlocking { sessions.end() }

    private fun text(value: String): ReadBuffer =
        BufferFactory.managed().allocate(value.length.bytes).also {
            it.writeText(value)
            it.resetForRead()
        }

    /**
     * A server that answers the first bytes of each bidirectional stream with "part" ([end] says whether with a FIN), then, when
     * [closesWith] is set, closes the session with that code.
     */
    private suspend fun <R> server(
        end: SendEnd,
        closesWith: UInt?,
        /** When set, the stream's handler holds the stream open (no FIN, no reset) until this completes. */
        holdUntil: CompletableDeferred<Unit>? = null,
        /** When set, the handler answers only once this completes. */
        holdBefore: CompletableDeferred<Unit>? = null,
        block: suspend (port: Int) -> R,
    ): R =
        bindHttp3(
            Quiche,
            tls = tls,
            at = BindTo.Ephemeral,
            quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped),
            webTransport = WebTransportUse.On(),
            onWebTransport = { offer ->
                offer.accept {
                    val session: ServerSession = this
                    handleStreams {
                        val stream = this as WebTransportStream
                        stream.receive.read { readString() }
                        holdBefore?.await()
                        val reply = text("part")
                        try {
                            stream.send.write(reply, end)
                        } finally {
                            reply.freeIfNeeded()
                        }
                        holdUntil?.await()
                        if (closesWith != null) {
                            val made = WebTransportClose.of(closesWith, "cut") as WebTransportCloseOf.Made
                            session.close(made.close)
                        }
                    }
                }
            },
            onRequest = { },
        ) { block(port) }.getOrElse { fail("server not serving: $it") }

    private suspend fun ByteStream.sendHi() {
        val out = text("hi")
        writeFully(out, writePolicy.toDuration())
        out.freeIfNeeded()
    }

    /** Reads to the stream's end: the text before it, and the end. */
    private suspend fun ByteStream.readToEnd(): Pair<String, End> {
        val got = StringBuilder()
        while (true) {
            val read = withTimeout(10.seconds) { read() }
            val bytes = read.fold({ it }, { return got.toString() to (it as End) })
            got.append(bytes.readText(bytes.remaining()))
            bytes.freeIfNeeded()
        }
    }

    @Test
    fun aStreamTheSessionsCloseCutAnswersThePeersClose() =
        recordedBlocking {
            server(SendEnd.More, closesWith = 9u) { port ->
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
                val stream = session.openBidiStream()
                stream.sendHi()
                val (text, end) = stream.readToEnd()
                assertTrue("part".startsWith(text), "bytes before the cut are a prefix of what was sent: $text")
                assertTrue(end is End.PeerClosed, "a stream cut by the peer's close answers it: $end")
                assertEquals(9L, ((end as End.PeerClosed).code as WireCode).wire)
            }
        }

    @Test
    fun aStreamOurCloseCutAnswersOurClose() =
        recordedBlocking {
            val held = CompletableDeferred<Unit>()
            server(SendEnd.More, closesWith = null, holdUntil = held) { port ->
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
                val stream = session.openBidiStream()
                stream.sendHi()
                val first = withTimeout(10.seconds) { stream.read() }.fold({ it }, { fail("expected bytes, got $it") })
                assertEquals("part", first.readText(first.remaining()))
                session.close(3u, "ours")
                // Only now may the server's handler return: until then the stream has no FIN, so it is cut by our close.
                held.complete(Unit)
                val (_, end) = stream.readToEnd()
                assertIs<End.WeClosed>(end)
                assertEquals(3L, (end.code as WireCode).wire)
            }
        }

    @Test
    fun aStreamWhoseFinArrivedBeforeTheCloseStillEndsFinished() =
        recordedBlocking {
            // The order is forced: the server's write with its FIN is answered before it closes, and this side reads nothing
            // until the session's end has been seen, so the bytes and the FIN are in QUIC when the close is processed.
            server(SendEnd.Finish, closesWith = 9u) { port ->
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
                val stream = session.openBidiStream()
                stream.sendHi()
                val closed = withTimeout(10.seconds) { session.awaitClosed() }
                assertTrue(session.isClosed, "the close was processed before the first read: $closed")
                val (text, end) = stream.readToEnd()
                assertEquals("part", text)
                assertIs<End.PeerFinished>(end)
                Unit
            }
        }

    @Test
    fun aReadParkedWhenTheBytesFinAndCloseCameInOnePassStillEndsFinished() =
        recordedBlocking {
            // The server answers only once the client's read is out, so the read is parked (or about to be) when the bytes, the FIN
            // and the close arrive together; the answer is the bytes and the FIN whichever way the two ends are processed.
            val go = CompletableDeferred<Unit>()
            server(SendEnd.Finish, closesWith = 9u, holdBefore = go) { port ->
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
                val stream = session.openBidiStream()
                stream.sendHi()
                val read = async { stream.readToEnd() }
                yield()
                go.complete(Unit)
                val (text, end) = read.await()
                assertEquals("part", text)
                assertIs<End.PeerFinished>(end)
                Unit
            }
        }
}

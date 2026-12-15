package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.h3.server.withHttp3Server
import com.ditchoom.http.h3.webtransport.WebTransportAppErrorCode
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
import com.ditchoom.http.h3.webtransport.WebTransportSessionEnd
import com.ditchoom.http.h3.webtransport.WebTransportStream
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.WebTransportViolation
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** The native facade carries a peer's stream reset code on the read, against a real http3 server. */
class NativeWebTransportResetCodeTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig(certChainPath = certPath("cert.crt"), privKeyPath = certPath("cert.key"))
    private val client = Http3WebTransportConfig(quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped))

    private fun text(value: String): ReadBuffer =
        BufferFactory.managed().allocate(value.length.bytes).also {
            it.writeText(value)
            it.resetForRead()
        }

    /** A server whose bidirectional streams read the first request, then reset their sending side with [resetCode]. */
    private suspend fun <R> resettingServer(
        resetCode: UInt,
        block: suspend (port: Int) -> R,
    ): R =
        withHttp3Server(
            Quiche,
            tlsConfig = tls,
            quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped),
            webTransport = WebTransportUse.On(),
            onWebTransport = { offer ->
                offer.accept {
                    handleStreams {
                        val stream = this as WebTransportStream
                        stream.receive.read { readString() }
                        stream.send.reset(WebTransportAppErrorCode(resetCode))
                    }
                }
            },
            onRequest = { },
        ) { block(port) }.getOrElse { fail("server not serving: $it") }

    private fun End.resetCode(): Long = ((assertIs<End.PeerReset>(this)).code as WireCode).wire

    private suspend fun readEnd(
        session: WebTransportSession,
        resetCode: UInt,
    ): End {
        val stream = session.openBidiStream()
        val out = text("hi")
        stream.writeFully(out, stream.writePolicy.toDuration())
        out.freeIfNeeded()
        val read: Outcome<ReadBuffer> = withTimeout(10.seconds) { stream.read() }
        return read.fold({ fail("expected the reset to end the read, got bytes for code $resetCode") }, { it as End })
    }

    @Test
    fun aPeersResetCodeIsCarriedOnTheRead() =
        recordedBlocking {
            resettingServer(487u) { port ->
                val session = webTransportSupport().connect("https://localhost:$port/wt", client)
                try {
                    assertEquals(487L, readEnd(session, 487u).resetCode())
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun aPeersResetWithCodeZeroIsCodeZeroNotNone() =
        recordedBlocking {
            resettingServer(0u) { port ->
                val session = webTransportSupport().connect("https://localhost:$port/wt", client)
                try {
                    assertEquals(0L, readEnd(session, 0u).resetCode())
                } finally {
                    session.close()
                }
            }
        }
}

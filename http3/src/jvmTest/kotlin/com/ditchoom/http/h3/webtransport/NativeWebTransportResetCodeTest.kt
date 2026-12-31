@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.io.Arrival
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportSession
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** The native facade carries a peer's stream reset code on the read, against a real http3 server. */
class NativeWebTransportResetCodeTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
    private val client = QuicClientOptions.Default.withCertificateCheck(QuicCertificateCheck.Skipped)
    private val sessions = SessionOwner()

    @AfterTest
    fun endSessions() = recordedBlocking { sessions.end() }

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
        bindHttp3(
            Quiche,
            tls = tls,
            at = BindTo.Ephemeral,
            quicOptions = QuicServerOptions.Default,
            options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
            onWebTransport = { offer ->
                offer.accept {
                    acceptEach { arrival ->
                        val stream = (arrival as Arrival.Confirmed).stream
                        stream.receive.read { readString() }
                        stream.send.reset(WebTransportAppErrorCode(resetCode))
                    }
                }
            },
            onRequest = { respond(h3Head(Status.NotFound)) },
        ) { block(port.number) }.getOrElse { fail("server not serving: $it") }

    private fun End.resetCode(): Long = ((assertIs<End.PeerReset>(this)).code as WireCode).wire

    private suspend fun readEnd(
        session: WebTransportSession,
        resetCode: UInt,
    ): End {
        val stream = session.openBidiStream()
        val out = text("hi")
        stream.write(out)
        out.freeIfNeeded()
        val read: Outcome<Int, Failure> = withTimeout(10.seconds) { stream.read { remaining } }
        return read.fold({ fail("expected the reset to end the read, got bytes for code $resetCode") }, { it as End })
    }

    @Test
    fun aPeersResetCodeIsCarriedOnTheRead() =
        recordedBlocking {
            resettingServer(487u) { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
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
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    assertEquals(0L, readEnd(session, 0u).resetCode())
                } finally {
                    session.close()
                }
            }
        }
}

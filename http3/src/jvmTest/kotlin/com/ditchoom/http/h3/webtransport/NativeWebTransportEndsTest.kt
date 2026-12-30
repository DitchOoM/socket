@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.webtransport.WebTransportAppErrorCode
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** How the native facade reports how a stream and a session ended, against a real http3 server. */
class NativeWebTransportEndsTest {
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

    @Test
    fun aPeersCloseEndsTheSessionAsPeerClosedWithItsCode() =
        recordedBlocking {
            bindHttp3(
                Quiche,
                tls = tls,
                at = BindTo.Ephemeral,
                quicOptions = QuicServerOptions.Default,
                options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                onWebTransport = { offer ->
                    offer.accept {
                        close(WebTransportAppErrorCode(9u), "server done")
                    }
                },
                onRequest = { respond(h3Head(Status.NotFound)) },
            ) {
                val session = sessions.connect("https://localhost:$port/wt", client)
                val end = withTimeout(10.seconds) { session.awaitEnd() }
                assertIs<End.PeerClosed>(end)
                assertEquals(9L, (end.code as WireCode).wire)
                assertEquals(PeerReason.of("server done").toString(), end.reason.toString())
            }.getOrElse { fail("server not serving: $it") }
        }

    @Test
    fun aSessionThatEndedWithoutACloseIsNotACleanClose() {
        val lost = SessionOver.connectionEnded(QuicConnectionEnd.Network.Gone.NoNetwork).end
        assertTrue(lost is End.Lost, "a lost connection: $lost")
        val violations =
            listOf(
                Http3Violation.WebTransportH3.WebTransportCloseCapsuleTooShort,
                Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8(),
                Http3Violation.WebTransportH3.WebTransportCloseReasonTooLong(1025.bytes),
                Http3Violation.WebTransportH3.WebTransportDrainNotEmpty(1.bytes),
                Http3Violation.WebTransportH3.WebTransportCapsuleProhibited(0x190b4d3e),
                Http3Violation.WebTransportH3.WebTransportBytesAfterClose,
                Http3Violation.WebTransportH3.WebTransportCapsuleTruncated(2.bytes),
                Http3Violation.Placement.UnexpectedFrame(0x4, Http3FrameContext.WEBTRANSPORT_CONNECT_STREAM),
                Http3Violation.Frame.VarIntTruncatedAtEnd,
            )
        for (violation in violations) {
            val over = SessionOver.violated(violation)
            val end = assertIs<End.Violated>(over.end, "$violation is told as what it is")
            assertEquals(assertIs<ConnectOwes.Reset>(over.owes).code, end.code.wire, "$violation has the code the stream is reset with")
        }
        val aborted = SessionOver.peerReset(com.ditchoom.quic.QuicAppErrorCode(5)).end
        assertEquals(5L, ((assertIs<End.PeerReset>(aborted)).code as WireCode).wire)
    }

    /** The connection a session ran on was closed in order: that closed no session, so none is told as closed. */
    @Test
    fun aConnectionClosedInOrderIsNoCloseOfItsSession() {
        val peer = SessionOver.connectionEnded(QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError)).end
        assertTrue(peer !is End.PeerClosed && peer !is End.WeClosed && peer !== End.PeerFinished, "$peer")
    }
}

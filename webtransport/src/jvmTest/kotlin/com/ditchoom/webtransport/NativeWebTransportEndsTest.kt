package com.ditchoom.webtransport

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
import com.ditchoom.http.h3.webtransport.WebTransportSessionEnd
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.WebTransportViolation
import com.ditchoom.outcome.End
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort

/** How the native facade reports how a stream and a session ended, against a real http3 server. */
class NativeWebTransportEndsTest {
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

    @Test
    fun aPeersCloseEndsTheSessionAsPeerClosedWithItsCode() =
        recordedBlocking {
            bindHttp3(
                Quiche,
                tls = tls,
                at = BindTo.Ephemeral,
                quicOptions = QuicOptions.Default.withPeerVerification(PeerVerification.Skipped),
                webTransport = WebTransportUse.On(),
                onWebTransport = { offer ->
                    offer.accept {
                        val made = WebTransportClose.of(9u, "server done")
                        close((made as WebTransportCloseOf.Made).close)
                    }
                },
                onRequest = { },
            ) {
                val session = sessions.connect(Dial("https://localhost:$port/wt", client))
                val end = withTimeout(10.seconds) { session.awaitEnd() }
                assertIs<End.PeerClosed>(end)
                assertEquals(9L, (end.code as WireCode).wire)
                assertEquals(WebTransportCloseInfo(9u, "server done"), session.awaitClosed())
            }.getOrElse { fail("server not serving: $it") }
        }

    @Test
    fun aSessionThatEndedWithoutACloseIsNotACleanClose() {
        val lost = WebTransportSessionEnd.ConnectionEnded(QuicConnectionEnd.Network.Lost).toEnd()
        assertTrue(lost is End.Lost, "a lost connection: $lost")
        val violated = WebTransportSessionEnd.PeerViolated(WebTransportViolation.ReasonNotUtf8).toEnd()
        assertTrue(violated !is End.PeerClosed && violated !is End.WeClosed, "a violation is not a close: $violated")
        val aborted = WebTransportSessionEnd.AbortedByPeer(com.ditchoom.quic.QuicAppErrorCode(5)).toEnd()
        assertEquals(5L, ((assertIs<End.PeerReset>(aborted)).code as WireCode).wire)
    }
}

@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsLoss
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.nodeModule
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server that begins a new handshake on an open TLS 1.2 connection (a late certificate request: Node's `renegotiate` on its own server).
 * Our client takes up none ([refuseRenegotiation]): it answers no_renegotiation, and Node's server then ends the connection with
 * handshake_failure. The read of our client ends after what came before it as a lost link that names that alert: a TLS failure with its
 * cause, never a clean end and never data that went on as if nothing was asked. A server that ignored the refusal would have the
 * connection go on: that is the server's choice, and no state of ours.
 */
class NodeServerAsksForANewHandshakeTests {
    @Test
    fun aServerThatAsksForANewHandshakeEndsTheReadWithTheAlertItAnsweredWith() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!cannotStartNodeTlsServerHere(NodeServerAsksForANewHandshakeTests::class)) {
                val options: dynamic = js("({})")
                options.key = AlpnTestCertificate.KEY_PEM
                options.cert = AlpnTestCertificate.CERT_PEM
                options.maxVersion = "TLSv1.2"
                val server: dynamic =
                    nodeModule("tls").createServer(options) { peer: dynamic ->
                        peer.on("error") { _: dynamic -> }
                        peer.write("before")
                        peer.renegotiate(js("({ requestCert: true, rejectUnauthorized: false })")) { _: dynamic -> }
                    }
                server.on("tlsClientError") { _: dynamic -> }
                val listening = CompletableDeferred<Unit>()
                server.listen(0, "127.0.0.1") { listening.complete(Unit) }
                listening.await()
                val port = (server.address().port as Number).toInt()
                try {
                    val client =
                        TcpConnection
                            .connect(
                                Dial("127.0.0.1", port),
                                TlsConfig.Insecure,
                                config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                            ).orReturn { error("no connection: $it") }
                    var text = ""
                    val end: Any =
                        try {
                            var ended: Any? = null
                            while (ended == null) {
                                client
                                    .read(Deadline.Within(20.seconds)) { copy() }
                                    .fold({
                                        text += it.readByteArray(it.remaining()).decodeToString()
                                        it.freeIfNeeded()
                                    }, { ended = it })
                            }
                            ended!!
                        } finally {
                            client.abort()
                        }
                    assertEquals("before", text)
                    val lost = assertIs<End.Lost>(end, "the end of the read: $end")
                    val heard = assertIs<HeardAlert.Told>(TlsLoss.alertOf(lost.why), "the loss names an alert: ${lost.why}")
                    assertEquals(TlsAlert.HandshakeFailure, heard.alert)
                } finally {
                    server.close()
                }
            }
        }
}

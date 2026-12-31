package com.ditchoom.tcp

import com.ditchoom.transport.nodeModule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A new handshake on an open TLS 1.2 connection is refused by our Node server, as on the other platforms: Node itself takes up three of them. */
class NodeRenegotiationTests {
    @Test
    fun aClientThatRenegotiatesIsToldNo() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            withTlsServer(NodeRenegotiationTests::class) { port ->
                val answer = CompletableDeferred<String>()
                val options: dynamic = js("({ rejectUnauthorized: false, maxVersion: 'TLSv1.2' })")
                options.port = port
                options.host = "127.0.0.1"
                val peer: dynamic = nodeModule("tls").connect(options)
                peer.on("error") { e: dynamic -> answer.complete("refused: ${e.message}") }
                peer.on("secureConnect") {
                    peer.renegotiate(js("({ rejectUnauthorized: false })")) { e: dynamic ->
                        answer.complete(if (e == null) "a new handshake was made" else "refused: ${e.message}")
                    }
                }
                val said = withTimeout(20.seconds) { answer.await() }
                peer.destroy()
                assertTrue(said.startsWith("refused") && said.contains("no renegotiation", ignoreCase = true), said)
            }
        }
}

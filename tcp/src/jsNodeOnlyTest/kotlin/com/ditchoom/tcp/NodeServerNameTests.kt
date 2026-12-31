package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The server's name on Node: each connection says itself whether it is checked, by its [CertificateCheck], and nothing that is set for the process
 * does. Over a real handshake, with a trust the test chooses.
 */
class NodeServerNameTests {
    private val required = TlsConfig.Default
    private val chainOnly =
        TlsConfig.Default.withCertificateCheck(
            CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped),
        )

    @Test
    fun anotherNameIsRefusedWhateverTheProcessAccepts() =
        serving(TlsNamesFixtures.NAMES) { trust, port ->
            withNodesCheck({ _, _ -> undefined }) {
                for (host in listOf("other.test", "a.b.wild.test", "192.0.2.2")) {
                    val said = trust.refusalOf(host, port, required)
                    assertContains(said, "not for $host: it is for names.test, xn--bcher-kva.example, *.wild.test")
                }
                for (host in listOf("names.test", "a.wild.test", "b\u00fccher.example", "192.0.2.1", "2001:db8::1")) {
                    assertEquals(HandshakeSeen.Full, trust.dial(host, port, required), host)
                }
            }
        }

    @Test
    fun aCommonNameIsNoServerName() =
        serving(TlsNamesFixtures.COMMON_NAME_ONLY) { trust, port ->
            assertContains(trust.refusalOf("names.test", port, required), "its common name is not used")
            assertEquals(HandshakeSeen.Full, trust.dial("names.test", port, chainOnly))
        }

    @Test
    fun aConnectionThatAsksForNoNameHasNoneWhateverTheProcessRefuses() =
        serving(TlsNamesFixtures.NAMES) { trust, port ->
            withNodesCheck({ _, _ -> js("new Error('the process accepts no name')") }) {
                assertEquals(HandshakeSeen.Full, trust.dial("other.test", port, chainOnly))
                assertEquals(HandshakeSeen.Full, trust.dial("other.test", port, TlsConfig.Insecure))
                assertEquals(HandshakeSeen.Full, trust.dial("names.test", port, required))
            }
        }

    /** Node asks no name of a resumed session: one made without the check is not offered where the name counts, and a refused server leaves none. */
    @Test
    fun aSessionMadeWithoutTheCheckIsNotResumedWithIt() =
        serving(TlsNamesFixtures.NAMES) { trust, port ->
            assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed), List(2) { trust.dial("other.test", port, chainOnly) })
            repeat(2) { assertContains(trust.refusalOf("other.test", port, required), "not for other.test") }
            var kept = 0
            trust.sessions(CertificateCheck.Required.Default).take(TlsPeer.of(Host("other.test"), Port(port), required)) { kept++ }
            assertEquals(0, kept, "a session of a refused server was kept")
        }

    /** The variable that has Node accept any chain where a connection does not say. */
    @Test
    fun theChainIsCheckedWhateverTheEnvironmentAccepts() =
        serving(TlsNamesFixtures.NAMES) { _, port ->
            val env: dynamic = js("process.env")
            env.NODE_TLS_REJECT_UNAUTHORIZED = "0"
            try {
                val stranger = NodeTrust { arrayOf(TlsNamesFixtures.STRANGER.certificate) }
                assertIs<TransportFailure.Tls>(assertFailsWith<TransportException> { stranger.dial("names.test", port, required) }.failure)
            } finally {
                js("delete process.env.NODE_TLS_REJECT_UNAUTHORIZED")
            }
        }

    private suspend fun NodeTrust.dial(
        host: String,
        port: Int,
        tls: TlsConfig,
    ): HandshakeSeen = NodeTcpConnection(anyNameIsLoopback(tls), NetworkBinding.DefaultRoute, this).handshakeAs(host, port)

    private suspend fun NodeTrust.refusalOf(
        host: String,
        port: Int,
        tls: TlsConfig,
    ): String {
        val failure = assertFailsWith<TransportException>(host) { dial(host, port, tls) }.failure
        val rejection = assertIs<TransportFailure.Tls.ServerCertificateRejected>(failure, host).rejection
        val why = assertIs<PeerCertificateRejection.ChainNotVerified>(rejection, host)
        assertEquals(ChainFault.NameMismatch, why.verdict.fault, host)
        return why.description
    }

    private suspend fun withNodesCheck(
        check: (dynamic, dynamic) -> dynamic,
        block: suspend () -> Unit,
    ) {
        val tls = nodeModule("tls")
        val before = tls.checkServerIdentity
        tls.checkServerIdentity = check
        try {
            block()
        } finally {
            tls.checkServerIdentity = before
        }
    }

    /** A TLS 1.3 server on loopback that answers as a [SessionTlsServer] does. */
    private fun serving(
        identity: TlsNamesFixtures.Identity,
        block: suspend (NodeTrust, Int) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 30.seconds) {
        val options: dynamic = js("({})")
        options.key = identity.key
        options.cert = identity.certificate
        val connections = ArrayList<dynamic>()
        val server: dynamic =
            nodeModule("tls").createServer(options) { peer: dynamic ->
                connections.add(peer)
                peer.on("error") { _: dynamic -> }
                peer.once(
                    "data",
                ) { _: dynamic -> peer.write((if (peer.isSessionReused()) HandshakeSeen.Resumed else HandshakeSeen.Full).name) }
            }
        server.on("tlsClientError") { _: dynamic -> }
        val listening = CompletableDeferred<Unit>()
        server.listen(0, "127.0.0.1") { listening.complete(Unit) }
        listening.await()
        try {
            block(NodeTrust { arrayOf(identity.certificate) }, (server.address().port as Number).toInt())
        } finally {
            server.close()
            connections.forEach { it.destroy() }
        }
    }
}

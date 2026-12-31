@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.nodeModule
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Whose clients a server lets in when its own PKCS#12 store holds the authority that signed it: here [NodePathFixtures.STRANGER]. */
class NodeClientCheckTests {
    private val fixtures = NodePathFixtures
    private val ofTheStoresAuthority = Client(fixtures.STRANGE_LEAF, fixtures.STRANGE_LEAF_KEY)
    private val ofTheNamedAuthority = Client(fixtures.LEAF + "\n" + fixtures.ISSUER, fixtures.LEAF_KEY)
    private val named = anchors(UNRELATED_ROOT_PEM + "\n" + fixtures.ROOT)

    @Test
    fun theAuthorityInTheServersStoreVouchesForNoClient() =
        eachWay { auth, version ->
            serving(auth(named)) { port ->
                assertEquals(Answer.Ended, dial(port, version, ofTheStoresAuthority).answer)
                val refused = nextRefusal()
                assertEquals(ChainFault.UntrustedIssuer, refused.verdict.fault)
                assertEquals(TrustStoreUsed.SuppliedAnchors, refused.trustStore)
                assertEquals(emptyList(), served, "the app saw nothing of it")
            }
        }

    @Test
    fun norDoesItBesideTheSystemsAndTheNamedOnes() =
        eachWay { auth, version ->
            val both = TrustedRoots.systemAnd(fixtures.ROOT.toReadBuffer()).fold({ it }, { fail("$it") })
            serving(auth(both)) { port ->
                assertEquals(Answer.Ended, dial(port, version, ofTheStoresAuthority).answer)
                assertEquals(TrustStoreUsed.SystemAndSupplied, nextRefusal().trustStore)
                assertEquals(emptyList(), served, "the app saw nothing of it")
            }
        }

    @Test
    fun norDoesItBesideTheSystemsAuthorities() =
        eachWay { auth, version ->
            serving(auth(TrustedRoots.System)) { port ->
                assertEquals(Answer.Ended, dial(port, version, ofTheStoresAuthority).answer)
                assertEquals(ChainFault.UntrustedIssuer, nextRefusal().verdict.fault)
            }
        }

    /** A session shows no more than the client's own certificate: what was between it and the authority is needed on every connection. */
    @Test
    fun aClientOfTheNamedAuthorityComesInEveryTime() =
        eachWay { auth, version ->
            serving(auth(named)) { port ->
                val first = dial(port, version, ofTheNamedAuthority)
                assertEquals(Answer.Served, first.answer)
                assertEquals(Answer.Served, dial(port, version, ofTheNamedAuthority, first.sessions).answer)
                val own = nodeCertificateOf(fixtures.LEAF).fingerprint256
                val issuer = nodeCertificateOf(fixtures.ISSUER).fingerprint256
                assertEquals(listOf(listOf(own, issuer), listOf(own, issuer)), served)
            }
        }

    @Test
    fun aRefusedClientDoesNotComeInWithTheSessionItWasGiven() =
        eachWay { auth, version ->
            serving(auth(named)) { port ->
                val first = dial(port, version, ofTheStoresAuthority)
                nextRefusal().let { }
                assertEquals(Answer.Ended, dial(port, version, ofTheStoresAuthority, first.sessions).answer)
                nextRefusal().let { }
            }
        }

    @Test
    fun aSessionWonUnderOtherAuthoritiesOpensNothing() =
        eachWay { auth, version ->
            serving(auth(anchors(fixtures.STRANGER))) { elsewhere ->
                val won = dial(elsewhere, version, ofTheStoresAuthority)
                assertEquals(Answer.Served, won.answer, "the control: there it is trusted")
                for (identity in listOf(storesIdentity(), testServerIdentity())) {
                    serving(auth(named), identity) { port ->
                        assertEquals(Answer.Ended, dial(port, version, ofTheStoresAuthority, won.sessions).answer)
                        assertEquals(ChainFault.UntrustedIssuer, nextRefusal().verdict.fault)
                    }
                }
            }
        }

    @Test
    fun anOptionalServerServesAClientWithoutACertificate() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            for (version in VERSIONS) {
                serving(ClientAuth.Optional(named)) { port ->
                    assertEquals(Answer.Served, dial(port, version, Client.WithoutACertificate).answer)
                    assertEquals(listOf(emptyList()), served)
                }
            }
        }

    /** Node takes the other way up, to an authority that nobody named, and says yes. Alone with this one it says INVALID_PURPOSE. */
    @Test
    fun anAuthorityForServersVouchesForNoClient() {
        val sent = listOf(fixtures.TWICE_SIGNED_LEAF, fixtures.ISSUER_FOR_ANY_USE, fixtures.ISSUER_FOR_SERVERS).map(::nodeCertificateOf)
        val pem = fixtures.ROOT_OF_THE_ISSUER_FOR_SERVERS
        val root = NodeRoots(arrayOf(pem), setOf(pem))
        val now = Instant.parse("2030-01-01T00:00:00Z")
        assertIs<CheckedPath.Found>(CheckedPath.of(sent, root, now, CertificateUse.Server)).let { }
        assertEquals(CheckedPath.None, CheckedPath.of(sent, root, now, CertificateUse.Client))
    }

    private enum class Answer { Served, Ended }

    private class Client(
        val chain: String,
        val key: String,
    ) {
        companion object {
            val WithoutACertificate = Client("", "")
        }
    }

    private class Dialled(
        val answer: Answer,
        val sessions: List<Any>,
    )

    private class Serving(
        val events: ServerEvents,
        /** The fingerprints of what each client that reached the app had sent. */
        val served: List<List<String>>,
    ) {
        suspend fun nextRefusal(): PeerCertificateRejection.ChainNotVerified {
            val why = assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure
            return assertIs(assertIs<TransportFailure.Tls.ClientCertificateRejected>(why).rejection)
        }
    }

    private fun eachWay(block: suspend (auth: (TrustedRoots) -> ClientAuth, version: String) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            for (version in VERSIONS) {
                block(ClientAuth::Required, version)
                block(ClientAuth::Optional, version)
            }
        }

    private fun anchors(pem: String): TrustedRoots = TrustedRoots.only(pem.toReadBuffer()).fold({ it }, { fail("$it") })

    private fun storesIdentity(): TlsIdentity =
        TlsIdentity.pkcs12(
            BufferFactory.managed().wrap(Base64.decode(NodePathFixtures.CLIENT_P12_WITH_THE_STRANGER)),
            "secret".toCharArray(),
        )

    private suspend fun serving(
        auth: ClientAuth,
        identity: TlsIdentity = storesIdentity(),
        block: suspend Serving.(port: Int) -> Unit,
    ) {
        val events = ServerEvents()
        val served = ArrayList<List<String>>()
        withTlsServer(
            NodeClientCheckTests::class,
            TlsServerConfig.of(identity).withClientAuth(auth),
            TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            handler = {
                served += fingerprints((tls as Tls.Negotiated).takePeerCertificates())
                write { writeText(GREETING) }.orThrow()
                echoUntilEnd()
            },
        ) { port -> Serving(events, served).block(port) }
    }

    private fun fingerprints(sent: PeerCertificates): List<String> =
        when (sent) {
            is PeerCertificates.Presented ->
                sent.chain.map { der ->
                    val base64 = Base64.encode(ByteArray(der.remaining()) { der[der.position() + it] })
                    nodeCertificateOf("-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----").fingerprint256
                }
            else -> emptyList()
        }

    /** Node's own client: it says which TLS version it speaks, and offers the last of [sessions]. */
    private suspend fun dial(
        port: Int,
        version: String,
        client: Client,
        sessions: List<Any> = emptyList(),
    ): Dialled {
        val options: dynamic = js("({ host: '127.0.0.1', rejectUnauthorized: false })")
        options.port = port
        options.minVersion = version
        options.maxVersion = version
        if (client.chain.isNotEmpty()) {
            options.cert = client.chain
            options.key = client.key
        }
        if (sessions.isNotEmpty()) options.session = sessions.last()
        val answer = CompletableDeferred<Answer>()
        val given = ArrayList<Any>()
        val socket: dynamic = nodeModule("tls").connect(options)
        socket.on("session") { session: dynamic -> given.add(session as Any) }
        socket.on("error") { _: dynamic -> }
        socket.on("data") { _: dynamic -> answer.complete(Answer.Served) }
        socket.on("close") { _: dynamic -> answer.complete(Answer.Ended) }
        try {
            return Dialled(withTimeout(10.seconds) { answer.await() }, given)
        } finally {
            socket.destroy()
        }
    }

    private companion object {
        val VERSIONS = listOf("TLSv1.2", "TLSv1.3")
        const val GREETING = "in"
    }
}

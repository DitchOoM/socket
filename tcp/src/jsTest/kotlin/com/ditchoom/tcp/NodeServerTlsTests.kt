@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.MinimumTlsVersion
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** Node's TLS server: client certificates, PKCS#12 identities, the minimum version, ALPN refusal, and what an unusable identity says. */
class NodeServerTlsTests {
    private val me = NodeServerTlsTests::class

    private fun pem(text: String): ReadBuffer = BufferFactory.Default.wrap(text.encodeToByteArray())

    private fun base64(text: String): ReadBuffer = BufferFactory.Default.wrap(decodeBase64(text))

    // The stdlib decoder, not Node's Buffer: the fixtures are built before withTlsServer decides the runtime has no
    // TLS server, and a browser run has no Buffer global (ReferenceError at fixture time instead of the loud skip).
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun decodeBase64(text: String): ByteArray =
        kotlin.io.encoding.Base64.Default
            .decode(text)

    private fun clientIdentity() = TlsIdentity.pem(pem(NodeTlsFixtures.CLIENT_CERT_PEM), pem(NodeTlsFixtures.CLIENT_KEY_PEM))

    private fun trustingCa(required: Boolean): ClientAuth {
        val trust = TrustedRoots.only(pem(NodeTlsFixtures.CA_PEM)).getOrElse { fail("$it") }
        return if (required) ClientAuth.Required(trust) else ClientAuth.Optional(trust)
    }

    private fun tls(auth: ClientAuth = ClientAuth.None) = testServerTls().withClientAuth(auth)

    private fun client(identity: TlsIdentity?) =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(10.seconds),
            tls = TlsConfig.Insecure.let { if (identity != null) it.withClientIdentity(identity) else it },
        )

    private suspend fun TcpConnection.echoOnce(text: String) {
        write { writeText(text) }.orThrow()
        assertEquals(text, readString(deadline = 5.seconds))
    }

    @Test
    fun aRequiredClientCertificateIsPresentedAndItsChainReported() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val seen = CompletableDeferred<PeerCertificates>()
            withTlsServer(me, tls(trustingCa(true)), handler = {
                seen.complete((tls as Tls.Negotiated).takePeerCertificates())
                echoUntilEnd()
            }) { port ->
                connectTcp(
                    Dial("127.0.0.1", port),
                    client(clientIdentity()),
                ) { echoOnce("mtls") }
                    .orReturn { error("no connection: $it") }
                val peer = assertIs<PeerCertificates.Presented>(withTimeout(10.seconds) { seen.await() })
                // The client sent its leaf alone: one DER certificate, the one in the PEM.
                assertEquals(1, peer.chain.size)
                assertEquals(
                    0x30,
                    peer.chain
                        .single()
                        .get(0)
                        .toInt(),
                )
            }
        }

    @Test
    fun aPkcs12ClientIdentityAndAPkcs12ServerIdentityTalk() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server =
                TlsServerConfig.of(
                    TlsIdentity.pkcs12(base64(NodeTlsFixtures.SERVER_P12_BASE64), NodeTlsFixtures.PASSWORD.toCharArray()),
                )
            val identity = TlsIdentity.pkcs12(base64(NodeTlsFixtures.CLIENT_P12_BASE64), NodeTlsFixtures.PASSWORD.toCharArray())
            withTlsServer(me, server.withClientAuth(trustingCa(true))) { port ->
                connectTcp(Dial("127.0.0.1", port), client(identity)) { echoOnce("p12") }.orReturn { error("no connection: $it") }
            }
        }

    @Test
    fun aRequiredClientCertificateThatNeverComesRefusesThatConnectionOnly() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            withTlsServer(me, tls(trustingCa(true)), TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer)) { port ->
                assertFails { connectTcp(Dial("127.0.0.1", port), client(null)) { echoOnce("x") }.orReturn { error("$it") } }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                assertEquals(PeerCertificateRejection.NoPeerCertificate, why.rejection)
                assertEquals<FailureKind>(FailureKind.notSecure, why.kind)
                connectTcp(Dial("127.0.0.1", port), client(clientIdentity())) { echoOnce("ok") }.orReturn { error("$it") }
            }
        }

    @Test
    fun aClientCertificateNoAnchorTrustsIsRefusedAsAnUntrustedChain() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val stranger = TlsIdentity.pem(pem(NodeTlsFixtures.STRANGER_CERT_PEM), pem(NodeTlsFixtures.STRANGER_KEY_PEM))
            withTlsServer(me, tls(trustingCa(true)), TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer)) { port ->
                assertFails { connectTcp(Dial("127.0.0.1", port), client(stranger)) { echoOnce("x") }.orReturn { error("$it") } }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection)
                assertEquals(ChainFault.UntrustedIssuer, chain.verdict.fault, "${chain.verdict}")
                assertEquals(TrustStoreUsed.SuppliedAnchors, chain.trustStore)
            }
        }

    @Test
    fun anExpiredClientCertificateIsRefusedAsExpired() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val expired = TlsIdentity.pem(pem(NodeTlsFixtures.EXPIRED_CLIENT_CERT_PEM), pem(NodeTlsFixtures.EXPIRED_CLIENT_KEY_PEM))
            withTlsServer(me, tls(trustingCa(true)), TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer)) { port ->
                assertFails { connectTcp(Dial("127.0.0.1", port), client(expired)) { echoOnce("x") }.orReturn { error("$it") } }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                assertEquals(ChainFault.Expired, assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection).verdict.fault)
            }
        }

    @Test
    fun anOptionalClientCertificateMayBeLeftOutButNotBeUntrusted() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val seen = ArrayList<PeerCertificates>()
            withTlsServer(me, tls(trustingCa(false)), TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer), handler = {
                seen += (tls as Tls.Negotiated).takePeerCertificates()
                echoUntilEnd()
            }) { port ->
                connectTcp(Dial("127.0.0.1", port), client(null)) { echoOnce("anon") }.orReturn { error("$it") }
                connectTcp(Dial("127.0.0.1", port), client(clientIdentity())) { echoOnce("known") }.orReturn { error("$it") }
                val stranger = TlsIdentity.pem(pem(NodeTlsFixtures.STRANGER_CERT_PEM), pem(NodeTlsFixtures.STRANGER_KEY_PEM))
                assertFails { connectTcp(Dial("127.0.0.1", port), client(stranger)) { echoOnce("x") }.orReturn { error("$it") } }
                assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                    assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                )
            }
            assertEquals(
                listOf("Anonymous", "Presented"),
                seen.map { if (it is PeerCertificates.Presented) "Presented" else it.toString() },
            )
        }

    @Test
    fun noClientAuthReportsAnAnonymousPeerEvenWhenOneOffersACertificate() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val seen = CompletableDeferred<PeerCertificates>()
            withTlsServer(me, tls(), handler = {
                seen.complete((tls as Tls.Negotiated).takePeerCertificates())
                echoUntilEnd()
            }) { port ->
                connectTcp(Dial("127.0.0.1", port), client(clientIdentity())) { echoOnce("n") }.orReturn { error("$it") }
                assertEquals(PeerCertificates.Anonymous, withTimeout(10.seconds) { seen.await() })
            }
        }

    @Test
    fun theMinimumVersionRefusesAnOlderClientAndNoOtherConnection() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            withTlsServer(
                me,
                tls().withMinimumVersion(MinimumTlsVersion.Tls13),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                val closed = CompletableDeferred<Unit>()
                val old: dynamic =
                    js(
                        "require('tls')",
                    ).connect(js("({ port: port, host: '127.0.0.1', rejectUnauthorized: false, maxVersion: 'TLSv1.2' })"))
                old.on("error") { _: dynamic -> closed.complete(Unit) }
                old.on("close") { _: dynamic -> closed.complete(Unit) }
                withTimeout(10.seconds) { closed.await() }
                events.next<HandshakeRefused>()
                connectTcp(Dial("127.0.0.1", port), client(null)) { echoOnce("ok") }.orReturn { error("$it") }
            }
        }

    @Test
    fun aClientOfferingNoProtocolTheServerPicksIsRefusedWithTheAlpnAlert() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val config = tls().withApplicationProtocols(ApplicationProtocol("h2"))
            withTlsServer(me, config, TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer)) { port ->
                val offering =
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(
                                10.seconds,
                            ),
                        tls = TlsConfig.Insecure.withApplicationProtocols(ApplicationProtocol("http/1.1")),
                    )
                assertFails { connectTcp(Dial("127.0.0.1", port), offering) { echoOnce("x") }.orReturn { error("$it") } }
                assertIs<TransportFailure.Tls.NoApplicationProtocol>(
                    assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                )
                val offeringIt =
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(
                                10.seconds,
                            ),
                        tls = TlsConfig.Insecure.withApplicationProtocols(ApplicationProtocol("h2")),
                    )
                connectTcp(Dial("127.0.0.1", port), offeringIt) {
                    assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol("h2")), (tls as Tls.Negotiated).alpn)
                    echoOnce("h2")
                }.orReturn { error("$it") }
            }
        }

    @Test
    fun aSecondConnectionResumesTheFirstsSession() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val resumptions = ArrayList<com.ditchoom.transport.tls.TlsResumption>()
            withTlsServer(me, handler = {
                resumptions += (tls as Tls.Negotiated).resumption
                echoUntilEnd()
            }) { port ->
                repeat(2) { connectTcp(Dial("127.0.0.1", port), client(null)) { echoOnce("r") }.orReturn { error("$it") } }
            }
            assertEquals(2, resumptions.size)
            assertTrue(resumptions[1] != com.ditchoom.transport.tls.TlsResumption.Full, "the second handshake was full: $resumptions")
        }

    @Test
    fun anAcceptedTlsSocketsReadsAreViewsOfNodesChunksHandedOver() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val accepted = CompletableDeferred<NodeSocket>()
            val release = CompletableDeferred<Unit>()
            withTlsServer(me, handler = {
                accepted.complete(this.engine as NodeSocket)
                release.await()
            }) { port ->
                val connecting = launch { connectTcp(Dial("127.0.0.1", port), client(null)) { release.await() } }
                val server = withTimeout(10.seconds) { accepted.await() }
                val chunk: dynamic = js("(function() { var big = Buffer.alloc(256, 0x55); return big.subarray(40, 50); })")()
                server.netSocket!!.asDynamic().emit("data", chunk)
                chunk.fill(0x21) // after delivery: zero-copy means the reader sees this
                val heard = server.read(Deadline.Within(5.seconds)) { copy() }.fold({ it }, { error("read failed: $it") })
                assertEquals(10, heard.remaining())
                assertTrue(heard.readByteArray(10).all { it == 0x21.toByte() }, "bytes must alias the chunk")
                release.complete(Unit)
                connecting.join()
            }
        }

    @Test
    fun anIdentityWhoseKeyIsAnotherCertificatesDoesNotBind() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val identity = TlsIdentity.pem(pem(AlpnTestCertificate.CERT_PEM), pem(NodeTlsFixtures.STRANGER_KEY_PEM))
            assertEquals(TlsIdentityFault.KeyDoesNotMatch, unbindable(TlsServerConfig.of(identity)))
        }

    @Test
    fun aWrongPkcs12PasswordDoesNotBind() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val identity = TlsIdentity.pkcs12(base64(NodeTlsFixtures.SERVER_P12_BASE64), "nope".toCharArray())
            assertEquals(TlsIdentityFault.WrongPassword, unbindable(TlsServerConfig.of(identity)))
        }

    @Test
    fun textThatIsNotPemDoesNotBind() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val junk = TlsIdentity.pem(pem("not a certificate"), pem("nor a key"))
            assertTrue(unbindable(TlsServerConfig.of(junk)) in setOf(TlsIdentityFault.Unreadable, TlsIdentityFault.Incomplete))
        }

    @Test
    fun aClientIdentityThatCannotBeReadFailsTheConnectWithATypedReason() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val junk = TlsIdentity.pem(pem("not a certificate"), pem(NodeTlsFixtures.CLIENT_KEY_PEM))
            val failure = TcpConnection.connect(Dial("127.0.0.1", 1), client(junk)).fold({ null }, { it })
            assertIs<TransportFailure.Tls.IdentityUnusable>(assertIs<NotOpened.BadSetup.TlsSetup>(failure).fault)
        }

    @Test
    fun theBuffersAnIdentityWasReadFromAreLeftWhereTheyWere() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val chain = pem(AlpnTestCertificate.CERT_PEM)
            val before = chain.position() to chain.remaining()
            withTlsServer(me, TlsServerConfig.of(TlsIdentity.pem(chain, pem(AlpnTestCertificate.KEY_PEM)))) { }
            assertEquals(before, chain.position() to chain.remaining())
        }

    private suspend fun unbindable(tls: TlsServerConfig): TlsIdentityFault {
        val why =
            TcpListener.bindLoopback(0, TransportConfig.Default.leaked(), tls = tls).fold({
                it.stopAccepting()
                error("bound")
            }, { it })
        val reason = assertIs<NotBound.BadSetup.TlsSetup>(why).fault
        return assertIs<TransportFailure.Tls.IdentityUnusable>(reason).fault
    }
}

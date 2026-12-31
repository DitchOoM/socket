@file:OptIn(ExperimentalSansIoApi::class, ExperimentalEncodingApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.LiveBuffers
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
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The Linux TLS server and client certificates (BoringSSL), against this library's own client: what the common tests cannot reach. */
class LinuxServerTlsTests {
    private fun text(pem: String) = BufferFactory.Default.wrap(pem.encodeToByteArray())

    private fun der(base64: String) = BufferFactory.Default.wrap(Base64.decode(base64))

    private val clientPem = TlsIdentity.pem(text(LinuxTestIdentities.CLIENT_CERT_PEM), text(LinuxTestIdentities.CLIENT_KEY_PEM))
    private val strangerPem = TlsIdentity.pem(text(LinuxTestIdentities.STRANGER_CERT_PEM), text(LinuxTestIdentities.STRANGER_KEY_PEM))
    private val clientP12 get() = TlsIdentity.pkcs12(der(LinuxTestIdentities.CLIENT_P12_BASE64), LinuxTestIdentities.PASSWORD.toCharArray())

    private fun requiring(required: Boolean = true): ClientAuth {
        val trust = TrustedRoots.only(text(LinuxTestIdentities.CLIENT_CERT_PEM)).getOrElse { fail("$it") }
        return if (required) ClientAuth.Required(trust) else ClientAuth.Optional(trust)
    }

    private fun connecting(identity: TlsIdentity?) =
        TcpConfig.client(
            TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
            tls =
                TlsConfig.Insecure.let {
                    if (identity !=
                        null
                    ) {
                        it.withClientIdentity(identity)
                    } else {
                        it
                    }
                },
        )

    private suspend fun dial(
        port: Int,
        config: TcpConfig,
        block: suspend TcpConnection.() -> Unit,
    ) {
        connectTcp(Dial("127.0.0.1", port), config, block = block).orReturn { error("no connection: $it") }
    }

    private suspend fun TcpConnection.roundTrip(text: String) {
        write { writeText(text) }.orThrow()
        assertEquals(text, readString(deadline = 5.seconds))
    }

    /** The chain is in the injected factory's memory: what nobody takes goes back with the connection. */
    @Test
    fun aClientsChainThatNobodyTookGoesBackWithTheConnection() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            suspend fun leftBy(identity: TlsIdentity?): Int {
                val memory = LiveBuffers(BufferFactory.Default)
                withTlsServer(
                    LinuxServerTlsTests::class,
                    testServerTls().withClientAuth(requiring(required = false)),
                    TransportConfig.Default.withBufferFactory(memory),
                ) { port -> dial(port, connecting(identity)) { roundTrip("mtls") } }
                assertTrue(memory.allocations > 0)
                return memory.live
            }
            assertEquals(leftBy(identity = null), leftBy(clientPem))
        }

    @Test
    fun aRequiredClientCertificateIsPresentedAndReportedAsDer() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val seen = CompletableDeferred<PeerCertificates>()
            withTlsServer(LinuxServerTlsTests::class, testServerTls().withClientAuth(requiring()), handler = {
                seen.complete((tls as Tls.Negotiated).takePeerCertificates())
                echoUntilEnd()
            }) { port ->
                dial(port, connecting(clientPem)) { roundTrip("mtls") }
                val peer = assertIs<PeerCertificates.Presented>(withTimeout(10.seconds) { seen.await() })
                val got = peer.chain.single()
                val body = LinuxTestIdentities.CLIENT_CERT_PEM.lines().filter { !it.startsWith("-----") }
                val expected = Base64.decode(body.joinToString(""))
                assertEquals(expected.toList(), List(got.remaining()) { got[got.position() + it] })
            }
        }

    @Test
    fun aPkcs12ClientIdentityIsPresentedToo() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(LinuxServerTlsTests::class, testServerTls().withClientAuth(requiring())) { port ->
                dial(port, connecting(clientP12)) { roundTrip("p12") }
            }
        }

    @Test
    fun aPkcs12ServerIdentityServesAClient() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val identity = TlsIdentity.pkcs12(der(LinuxTestIdentities.SERVER_P12_BASE64), LinuxTestIdentities.PASSWORD.toCharArray())
            withTlsServer(LinuxServerTlsTests::class, TlsServerConfig.of(identity)) { port ->
                dial(port, connecting(null)) { roundTrip("p12 server") }
            }
        }

    @Test
    fun aRequiredCertificateThatNeverComesRefusesThatConnectionOnly() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val events = ServerEvents()
            withTlsServer(
                LinuxServerTlsTests::class,
                testServerTls().withClientAuth(requiring()),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                // TLS 1.3 completes the client's handshake before the server's verdict: the client sees it on its first read.
                assertFails { dial(port, connecting(null)) { roundTrip("x") } }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                assertEquals(PeerCertificateRejection.NoPeerCertificate, why.rejection)
                assertEquals<FailureKind>(FailureKind.notSecure, why.kind)
                dial(port, connecting(clientPem)) { roundTrip("ok") }
            }
        }

    @Test
    fun aCertificateNoAnchorTrustsIsRefusedAsAnUntrustedChain() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val events = ServerEvents()
            withTlsServer(
                LinuxServerTlsTests::class,
                testServerTls().withClientAuth(requiring()),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                assertFails { dial(port, connecting(strangerPem)) { roundTrip("x") } }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection)
                assertEquals(TrustStoreUsed.SuppliedAnchors, chain.trustStore)
                assertTrue(chain.verdict.fault in setOf(ChainFault.UntrustedIssuer, ChainFault.Other), "${chain.verdict}")
            }
        }

    /** Roots beside the system's: the app's authority vouches for its client, nobody does for a stranger, and the refusal names both. */
    @Test
    fun anAuthorityBesideTheSystemsVouchesForItsClientAndForNoOther() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val events = ServerEvents()
            val both = TrustedRoots.systemAnd(text(LinuxTestIdentities.CLIENT_CERT_PEM)).getOrElse { fail("$it") }
            withTlsServer(
                LinuxServerTlsTests::class,
                testServerTls().withClientAuth(ClientAuth.Required(both)),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                dial(port, connecting(clientPem)) { roundTrip("ok") }
                assertFails { dial(port, connecting(strangerPem)) { roundTrip("x") } }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection)
                assertEquals(TrustStoreUsed.SystemAndSupplied, chain.trustStore)
            }
        }

    @Test
    fun anOptionalCertificateMayBeLeftOutAndIsReportedAnonymous() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val seen = CompletableDeferred<PeerCertificates>()
            withTlsServer(LinuxServerTlsTests::class, testServerTls().withClientAuth(requiring(required = false)), handler = {
                seen.complete((tls as Tls.Negotiated).takePeerCertificates())
                echoUntilEnd()
            }) { port ->
                dial(port, connecting(null)) { roundTrip("anon") }
                assertEquals(PeerCertificates.Anonymous, withTimeout(10.seconds) { seen.await() })
            }
        }

    @Test
    fun aClientOfferingNothingTheServerPicksIsRefusedWithTheAlpnAlert() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val events = ServerEvents()
            withTlsServer(
                LinuxServerTlsTests::class,
                testServerTls().withApplicationProtocols(listOf(ApplicationProtocol("h2"))),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                val config =
                    TcpConfig.client(
                        connecting(null).transport,
                        tls = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol("http/1.1"))),
                    )
                assertFails { dial(port, config) { roundTrip("x") } }
                assertIs<TransportFailure.Tls.NoApplicationProtocol>(
                    assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                )
            }
        }

    @Test
    fun anIdentityThatCannotBeUsedDoesNotBind() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            suspend fun fault(identity: TlsIdentity): TlsIdentityFault {
                val bound = TcpListener.bindLoopback(0, TransportConfig.Default.leaked(), tls = TlsServerConfig.of(identity))
                val why = assertIs<NotBound.BadSetup.TlsSetup>(bound.fold({ error("bound") }, { it })).fault
                return assertIs<TransportFailure.Tls.IdentityUnusable>(why).fault
            }
            val serverCert = text(AlpnTestCertificate.CERT_PEM)
            assertEquals(TlsIdentityFault.KeyDoesNotMatch, fault(TlsIdentity.pem(serverCert, text(LinuxTestIdentities.CLIENT_KEY_PEM))))
            assertEquals(TlsIdentityFault.Unreadable, fault(TlsIdentity.pem(text("not a certificate"), text(AlpnTestCertificate.KEY_PEM))))
            assertEquals(
                TlsIdentityFault.WrongPassword,
                fault(TlsIdentity.pkcs12(der(LinuxTestIdentities.SERVER_P12_BASE64), "wrong".toCharArray())),
            )
            val notAStore = TlsIdentity.pkcs12(text("not a store"), LinuxTestIdentities.PASSWORD.toCharArray())
            assertEquals(TlsIdentityFault.Unreadable, fault(notAStore))
        }

    @Test
    fun aClientIdentityThatCannotBeUsedFailsTheConnectWithATypedReason() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(LinuxServerTlsTests::class) { port ->
                val junk = TlsIdentity.pem(text("not a certificate"), text(LinuxTestIdentities.CLIENT_KEY_PEM))
                val failure = TcpConnection.connect(Dial("127.0.0.1", port), connecting(junk)).fold({ null }, { it })
                assertEquals(
                    TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Unreadable),
                    assertIs<NotOpened.BadSetup.TlsSetup>(failure).fault,
                )
            }
        }

    /** Reported, not asserted: handshake time of this library's client against this library's server on loopback. */
    @Test
    fun handshakeTimeOursToOurs() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(LinuxServerTlsTests::class, handler = { echoUntilEnd() }) { port ->
                val times = ArrayList<Long>()
                repeat(WARMUP + MEASURED) { n ->
                    val mark = TimeSource.Monotonic.markNow()
                    dial(port, connecting(null)) {
                        if (n >= WARMUP) times += mark.elapsedNow().inWholeMicroseconds
                    }
                }
                times.sort()
                println(
                    "[handshake] ours<->ours loopback TLS 1.3 connect+handshake: n=${times.size} p50=${times[times.size / 2]} us " +
                        "p90=${times[times.size * 9 / 10]} us min=${times.first()} us",
                )
            }
        }

    private companion object {
        const val WARMUP = 20
        const val MEASURED = 200
    }
}

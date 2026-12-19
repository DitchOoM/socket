@file:OptIn(ExperimentalSansIoApi::class, ExperimentalEncodingApi::class, InternalSocketApi::class, ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSHomeDirectory
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * What the Apple TLS server and client identity add to the common [ServerTlsTests]: identities built in memory from PKCS#12
 * (no keychain; PEM is refused, typed), mutual TLS with anchors-only trust, and the typed refusals.
 */
class AppleServerTlsTests {
    /**
     * A process `simctl spawn --standalone` started has no trust daemon, so every trust evaluation answers errSecInternal (-26276):
     * a server there refuses every client certificate, the valid ones too. The tests that depend on trust (an acceptance, or a
     * refusal that must be for the chain) record a loud skip there instead of passing or failing for that reason.
     */
    private fun simulatorCannotEvaluateTrust(): Boolean = secTrustCannotRun(AppleServerTlsTests::class)

    private fun buffer(text: String): ReadBuffer = BufferFactory.Default.wrap(text.encodeToByteArray())

    private fun pem(
        cert: String,
        key: String,
    ): TlsIdentity = TlsIdentity.pem(buffer(cert), buffer(key))

    private fun p12(
        base64: String = MtlsTestMaterial.CLIENT_P12_BASE64,
        password: String = MtlsTestMaterial.P12_PASSWORD,
    ): TlsIdentity = TlsIdentity.pkcs12(BufferFactory.Default.wrap(Base64.decode(base64)), password.toCharArray())

    private fun derOf(pem: String): List<Byte> = Base64.decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString("")).toList()

    private fun mutual(auth: ClientAuth = ClientAuth.Required(ClientTrust.Anchors(buffer(MtlsTestMaterial.CA_CERT)))) =
        testServerTls().withClientAuth(auth)

    private fun client(identity: TlsIdentity?) =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withConnectTimeout(10.seconds),
            tls = TlsConfig.Insecure.let { if (identity == null) it else it.withClientIdentity(identity) },
        )

    private suspend fun connectsWith(
        identity: TlsIdentity?,
        port: Int,
    ) {
        connectTcp(Dial(LOOPBACK, port), client(identity)) {
            write { writeText("mtls") }.orThrow()
            assertEquals("mtls", readString(deadline = 5.seconds))
        }.orReturn { error("no connection: $it") }
    }

    @Test
    fun aClientPresentsItsPkcs12IdentityAndTheServerReportsTheChainItSaw() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (simulatorCannotEvaluateTrust()) return@runTestNoTimeSkipping
            val seen = CompletableDeferred<PeerCertificates>()
            withTlsServer(AppleServerTlsTests::class, mutual(), handler = {
                seen.complete((tls as Tls.Negotiated).peerCertificates)
                echoUntilEnd()
            }) { port ->
                connectsWith(p12(), port)
                val peer = assertIs<PeerCertificates.Presented>(withTimeout(10.seconds) { seen.await() })
                val der = peer.chain.first()
                assertEquals(derOf(MtlsTestMaterial.CLIENT_CERT), List(der.remaining()) { der[der.position() + it] })
            }
        }

    @Test
    fun anRsaPkcs12IdentityIsPresentedToo() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (simulatorCannotEvaluateTrust()) return@runTestNoTimeSkipping
            withTlsServer(AppleServerTlsTests::class, mutual()) { port ->
                connectsWith(p12(MtlsTestMaterial.RSA_CLIENT_P12_BASE64), port)
            }
        }

    @Test
    fun aServerPresentsAPkcs12Identity() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(AppleServerTlsTests::class, TlsServerConfig.of(p12())) { port -> connectsWith(null, port) }
        }

    @Test
    fun aServerRequiringACertificateRefusesAClientThatPresentsNone() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (simulatorCannotEvaluateTrust()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            withTlsServer(
                AppleServerTlsTests::class,
                mutual(),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                assertFails { connectsWith(null, port) }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                assertEquals(PeerCertificateRejection.NoPeerCertificate, why.rejection)
                // The listener goes on.
                connectsWith(p12(), port)
            }
        }

    @Test
    fun aServerRefusesAClientCertificateNoAnchorVouchesFor() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (simulatorCannotEvaluateTrust()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            withTlsServer(
                AppleServerTlsTests::class,
                mutual(),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                assertFails { connectsWith(p12(MtlsTestMaterial.STRANGER_P12_BASE64), port) }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection)
                assertEquals(TrustStoreUsed.SuppliedAnchors, chain.trustStore)
            }
        }

    @Test
    fun optionalClientAuthIsRefusedAtBindNotServedAsAnotherMode() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val bound =
                TcpListener.bindLoopback(
                    0,
                    TransportConfig.Default.leaked(),
                    tls = mutual(ClientAuth.Optional(ClientTrust.Anchors(buffer(MtlsTestMaterial.CA_CERT)))),
                )
            val why = assertIs<NotBound>(bound.fold({ null }, { it })).why
            assertEquals(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ClientAuthOptionalUnsupported), why)
        }

    @Test
    fun aServerIdentityThatCannotBeUsedFailsTheBindWithATypedFault() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            suspend fun faultOf(identity: TlsIdentity): TlsIdentityFault {
                val bound = TcpListener.bindLoopback(0, TransportConfig.Default.leaked(), tls = TlsServerConfig.of(identity))
                val why = assertIs<NotBound>(bound.fold({ null }, { it })).why
                return assertIs<ConnectionFailureReason.TlsIdentityUnusable>(why).fault
            }
            assertEquals(TlsIdentityFault.Incomplete, faultOf(p12(MtlsTestMaterial.CERTIFICATE_ONLY_P12_BASE64)))
            assertEquals(TlsIdentityFault.WrongPassword, faultOf(p12(password = "not the password")))
            assertEquals(TlsIdentityFault.Unreadable, faultOf(TlsIdentity.pkcs12(buffer("not a store"), "x".toCharArray())))
        }

    @Test
    fun aPemServerIdentityFailsTheBindWithATypedFaultNeverSilently() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val bound =
                TcpListener.bindLoopback(
                    0,
                    TransportConfig.Default.leaked(),
                    tls = TlsServerConfig.of(pem(MtlsTestMaterial.CLIENT_CERT, MtlsTestMaterial.CLIENT_KEY)),
                )
            val why = assertIs<NotBound>(bound.fold({ null }, { it })).why
            assertEquals(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.PemUnsupportedOnPlatform), why)
        }

    @Test
    fun aPemClientIdentityFailsTheConnectWithATypedReasonNeverSilently() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val failure =
                TcpConnection
                    .connect(Dial(LOOPBACK, 1), client(pem(MtlsTestMaterial.CLIENT_CERT, MtlsTestMaterial.CLIENT_KEY)))
                    .fold({ null }, { it })
            assertEquals(
                TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.PemUnsupportedOnPlatform),
                assertIs<Unreachable>(failure).why,
            )
        }

    @Test
    fun aClientIdentityThatCannotBeUsedFailsTheConnectWithATypedReason() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val failure =
                TcpConnection.connect(Dial(LOOPBACK, 1), client(p12(MtlsTestMaterial.CERTIFICATE_ONLY_P12_BASE64))).fold({ null }, { it })
            assertEquals(
                TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete),
                assertIs<Unreachable>(failure).why,
            )
        }

    @Test
    fun makingAnIdentityLeavesTheLoginKeychainUntouched() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val keychain = NSHomeDirectory() + "/Library/Keychains/login.keychain-db"

            fun modified(): NSDate? =
                NSFileManager.defaultManager
                    .attributesOfItemAtPath(keychain, null)
                    ?.get(NSFileModificationDate) as? NSDate

            val before = modified()
            if (before == null) {
                // No login keychain to compare (iOS, or a host without one).
                recordSkip(
                    AppleServerTlsTests::class,
                    SkipReason.TransportUnavailable("no login keychain on this host"),
                    gate = SkipGate.HostCannotProvideIt("login keychain"),
                )
                return@runTestNoTimeSkipping
            }
            repeat(3) {
                withTlsServer(AppleServerTlsTests::class, TlsServerConfig.of(p12())) { port ->
                    connectsWith(p12(MtlsTestMaterial.RSA_CLIENT_P12_BASE64), port)
                }
            }
            assertEquals(before, modified())
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}

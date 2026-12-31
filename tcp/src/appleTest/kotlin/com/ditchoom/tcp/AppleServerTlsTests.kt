@file:OptIn(ExperimentalSansIoApi::class, ExperimentalEncodingApi::class, InternalSocketApi::class, ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.nwhelpers.IdentityFaultSystem
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.PeerCertificates
import com.ditchoom.transport.tls.Tls
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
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
import kotlin.test.assertTrue
import kotlin.test.fail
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

    private fun mutual(
        auth: ClientAuth = ClientAuth.Required(TrustedRoots.only(buffer(MtlsTestMaterial.CA_CERT)).getOrElse { fail("$it") }),
    ) = testServerTls().withClientAuth(auth)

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
                seen.complete((tls as Tls.Negotiated).takePeerCertificates())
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
    fun theAuthorityInTheServersStoreVouchesForNoClient() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (simulatorCannotEvaluateTrust()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val named = ClientAuth.Required(TrustedRoots.only(buffer(MtlsTestMaterial.STRANGER_CERT)).getOrElse { fail("$it") })
            withTlsServer(
                AppleServerTlsTests::class,
                TlsServerConfig.of(p12()).withClientAuth(named),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                assertFails { connectsWith(p12(MtlsTestMaterial.RSA_CLIENT_P12_BASE64), port) }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection).let { }
                connectsWith(p12(MtlsTestMaterial.STRANGER_P12_BASE64), port)
            }
        }

    /** Roots beside the system's: the app's authority vouches for its client, nobody does for a stranger, and the refusal names both. */
    @Test
    fun anAuthorityBesideTheSystemsVouchesForItsClientAndForNoOther() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (simulatorCannotEvaluateTrust()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val both = TrustedRoots.systemAnd(buffer(MtlsTestMaterial.CA_CERT)).getOrElse { fail("$it") }
            withTlsServer(
                AppleServerTlsTests::class,
                testServerTls().withClientAuth(ClientAuth.Required(both)),
                TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer),
            ) { port ->
                connectsWith(p12(), port)
                assertFails { connectsWith(p12(MtlsTestMaterial.STRANGER_P12_BASE64), port) }
                val why =
                    assertIs<TransportFailure.Tls.ClientCertificateRejected>(
                        assertIs<TransportException>(events.next<HandshakeRefused>().failure).failure,
                    )
                val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(why.rejection)
                assertEquals(TrustStoreUsed.SystemAndSupplied, chain.trustStore)
            }
        }

    @Test
    fun optionalClientAuthIsRefusedAtBindNotServedAsAnotherMode() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val bound =
                TcpListener.bindLoopback(
                    0,
                    TransportConfig.Default.leaked(),
                    tls = mutual(ClientAuth.Optional(TrustedRoots.only(buffer(MtlsTestMaterial.CA_CERT)).getOrElse { fail("$it") })),
                )
            val why = assertIs<NotBound.BadSetup.TlsSetup>(bound.fold({ null }, { it })).fault
            assertEquals(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ClientAuthOptionalUnsupported), why)
        }

    @Test
    fun aServerIdentityThatCannotBeUsedFailsTheBindWithATypedFault() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            suspend fun faultOf(identity: TlsIdentity): TlsIdentityFault {
                val bound = TcpListener.bindLoopback(0, TransportConfig.Default.leaked(), tls = TlsServerConfig.of(identity))
                val why = assertIs<NotBound.BadSetup.TlsSetup>(bound.fold({ null }, { it })).fault
                return assertIs<TransportFailure.Tls.IdentityUnusable>(why).fault
            }
            assertEquals(TlsIdentityFault.Incomplete, faultOf(p12(MtlsTestMaterial.CERTIFICATE_ONLY_P12_BASE64)))
            assertEquals(TlsIdentityFault.Incomplete, faultOf(p12(KEY_ONLY_P12_BASE64)))
            assertEquals(TlsIdentityFault.WrongPassword, faultOf(p12(password = "not the password")))
            assertEquals(TlsIdentityFault.Unreadable, faultOf(TlsIdentity.pkcs12(buffer("not a store"), "x".toCharArray())))
        }

    /**
     * `SecPKCS12Import` answers errSecSuccess with no identity for a whole store too, when the system's trust service gave no chain, and the
     * same for a store that lacks its key. Only the second is the store's fault. The answer is given here as the system gives it, since no
     * test can make the trust service fail.
     */
    @Test
    fun anImportThatGaveNoIdentityIsTheStoresFaultOnlyWhenTheStoreShowsIt() {
        fun why(
            base64: String,
            status: Int,
        ) = whyNoIdentity(BufferFactory.Default.wrap(Base64.decode(base64)).toNSData(), status)

        fun unusable(fault: TlsIdentityFault) = TransportFailure.Tls.IdentityUnusable(fault)

        for (whole in listOf(MtlsTestMaterial.CLIENT_P12_BASE64, MtlsTestMaterial.RSA_CLIENT_P12_BASE64, CompliantTestCertificatePem.P12)) {
            // errSecSuccess, errSecInternalComponent, errSecInteractionNotAllowed, errSecNotAvailable, errSecInternal, errSecAllocate
            for (status in listOf(0, -2070, -25308, -25291, -26276, -108)) {
                val said = assertIs<TlsFault.IdentityNotMade>(why(whole, status))
                assertTrue("OSStatus $status" in said.description, said.description)
            }
            assertEquals<TransportFailure>(unusable(TlsIdentityFault.WrongPassword), why(whole, -25293))
            assertEquals<TransportFailure>(unusable(TlsIdentityFault.Unreadable), why(whole, -26275))
        }
        assertEquals<TransportFailure>(unusable(TlsIdentityFault.Incomplete), why(MtlsTestMaterial.CERTIFICATE_ONLY_P12_BASE64, 0))
        assertEquals<TransportFailure>(unusable(TlsIdentityFault.Incomplete), why(KEY_ONLY_P12_BASE64, 0))
    }

    /** The server's identity and the client's are PEM, EC and RSA; a client that presented nothing would be refused. */
    @Test
    fun aPemIdentityIsPresentedByAServerAndByAClient() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(AppleServerTlsTests::class, TlsServerConfig.of(pem(MtlsTestMaterial.CLIENT_CERT, EC_KEY_WITH_NO_PUBLIC_PART))) {
                connectsWith(null, it)
            }
            withTlsServer(
                AppleServerTlsTests::class,
                TlsServerConfig.of(pem(MtlsTestMaterial.RSA_CLIENT_CERT, MtlsTestMaterial.RSA_CLIENT_KEY)),
            ) {
                connectsWith(null, it)
            }
            if (simulatorCannotEvaluateTrust()) return@runTestNoTimeSkipping
            withTlsServer(AppleServerTlsTests::class, mutual()) { port ->
                connectsWith(pem(MtlsTestMaterial.CLIENT_CERT + "\n" + MtlsTestMaterial.CA_CERT, MtlsTestMaterial.CLIENT_KEY), port)
                connectsWith(pem(MtlsTestMaterial.RSA_CLIENT_CERT, MtlsTestMaterial.RSA_CLIENT_KEY), port)
            }
        }

    /**
     * LibreSSL, which is macOS's own `openssl`, writes an EC private key without its leading zero bytes, against RFC 5915 section 3: one key of
     * 256. `SecPKCS12Import` answers errSecSuccess with no identity for a store of such a key (3 of 1,200 stores, exactly the 3 with 31 bytes,
     * 2026-12-31), which no byte of the store shows, as the key in it is encrypted. The same key as PEM is one to us.
     */
    @Test
    fun aPemKeyWithoutItsLeadingZeroIsAnIdentity() =
        runTest {
            val made = pem(ShortEcKey.CERT, ShortEcKey.KEY).toNwIdentity()
            assertTrue(made.toString().isNotEmpty())
        }

    @Test
    fun aPemIdentityThatCannotBeUsedSaysWhy() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            suspend fun faultOf(
                cert: String,
                key: String,
            ): TlsIdentityFault {
                val failure = TcpConnection.connect(Dial(LOOPBACK, 1), client(pem(cert, key))).fold({ null }, { it })
                return assertIs<TransportFailure.Tls.IdentityUnusable>(assertIs<NotOpened.BadSetup.TlsSetup>(failure).fault).fault
            }
            val cert = MtlsTestMaterial.CLIENT_CERT
            val rsa = MtlsTestMaterial.RSA_CLIENT_CERT
            assertEquals(TlsIdentityFault.KeyDoesNotMatch, faultOf(cert, MtlsTestMaterial.STRANGER_KEY))
            assertEquals(TlsIdentityFault.KeyDoesNotMatch, faultOf(cert, MtlsTestMaterial.RSA_CLIENT_KEY))
            assertEquals(TlsIdentityFault.KeyDoesNotMatch, faultOf(rsa, MtlsTestMaterial.CLIENT_KEY))
            assertEquals(TlsIdentityFault.UnsupportedKeyAlgorithm, faultOf(cert, ED25519_KEY))
            assertEquals(TlsIdentityFault.Incomplete, faultOf("", MtlsTestMaterial.CLIENT_KEY))
            assertEquals(TlsIdentityFault.Incomplete, faultOf(cert, cert))
            assertEquals(TlsIdentityFault.Unreadable, faultOf("not a certificate", MtlsTestMaterial.CLIENT_KEY))
            // Cut anywhere, the key is unreadable and never read past its end.
            val der =
                Base64.decode(
                    MtlsTestMaterial.CLIENT_KEY
                        .lines()
                        .filterNot { it.startsWith("-----") }
                        .joinToString(""),
                )
            for (size in 1 until der.size) {
                val cut = "-----BEGIN PRIVATE KEY-----\n${Base64.encode(der.copyOf(size))}\n-----END PRIVATE KEY-----"
                assertEquals(TlsIdentityFault.Unreadable, faultOf(cert, cut), "$size bytes of the key")
            }
        }

    /** Of a leaf and its own key the system gave no identity: no test can make it do so, so the answer is given here. The same call may succeed later. */
    @OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
    @Test
    fun anIdentityTheSystemDidNotMakeMayBeMadeLater() {
        val why = whyNoPemIdentity(IdentityFaultSystem)
        assertIs<TlsFault.IdentityNotMade>(why)
        assertEquals<FailureKind>(FailureKind.busy, why.kind)
    }

    @Test
    fun aClientIdentityThatCannotBeUsedFailsTheConnectWithATypedReason() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val failure =
                TcpConnection.connect(Dial(LOOPBACK, 1), client(p12(MtlsTestMaterial.CERTIFICATE_ONLY_P12_BASE64))).fold({ null }, { it })
            assertEquals(
                TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.Incomplete),
                assertIs<NotOpened.BadSetup.TlsSetup>(failure).fault,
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
            } else {
                repeat(3) {
                    withTlsServer(AppleServerTlsTests::class, TlsServerConfig.of(p12())) { port ->
                        connectsWith(p12(MtlsTestMaterial.RSA_CLIENT_P12_BASE64), port)
                        connectsWith(pem(MtlsTestMaterial.CLIENT_CERT, MtlsTestMaterial.CLIENT_KEY), port)
                    }
                }
                assertEquals(before, modified())
            }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"

        /** [MtlsTestMaterial.CLIENT_KEY] without the public key that RFC 5915 lets a writer leave out. */
        const val EC_KEY_WITH_NO_PUBLIC_PART =
            "-----BEGIN PRIVATE KEY-----\n" +
                "MEECAQAwEwYHKoZIzj0CAQYIKoZIzj0DAQcEJzAlAgEBBCCPL9xqEiie8spZWsOhRgmfTXLdEv8oDBtBosBenw4Qzg==\n" +
                "-----END PRIVATE KEY-----"

        /** A key of an algorithm Security has no `SecKey` for; made up, of the bytes 0 to 31. */
        const val ED25519_KEY =
            "-----BEGIN PRIVATE KEY-----\nMC4CAQAwBQYDK2VwBCIEIAABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4f\n-----END PRIVATE KEY-----"

        /** A store with a private key and no certificate, under [MtlsTestMaterial.P12_PASSWORD]; a throwaway key. */
        const val KEY_ONLY_P12_BASE64 =
            "MIIBKwIBAzCB8gYJKoZIhvcNAQcBoIHkBIHhMIHeMIHbBgkqhkiG9w0BBwGggc0EgcowgccwgcQGCyqGSIb3DQEMCgECoIG0MIGx" +
                "MBwGCiqGSIb3DQEMAQMwDgQI5rnwVgQrJ0UCAggABIGQ7pXp9nOG7Tp98r4KsTIyfvnj929CmRGrgIsBD+lrcyw9cwzK7i6kMr7N" +
                "GW130rHRuMAhl9uxng/qpKHBgQgSr5IU1j6Dg2sRme4UgMR8NtV6uuNggOxi/sKobH6nttPLdcb0E+TZR5fv00nswRJ6rwyYN2rw" +
                "E6cdOi8R8SAPY3BGst/3+jCWXEjQ7V/mUJNkMDEwITAJBgUrDgMCGgUABBS4DESNhJp0QJ3o3JB8zIJAHsiaqQQIbJDoys0+NacC" +
                "AggA"
    }
}

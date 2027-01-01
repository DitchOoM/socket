@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.fromHexString
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ChainRole
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.SystemTrustVerdict
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.transport.tls.appleSystemJudge
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Who judges a server's chain, on macOS as on iOS, tvOS and watchOS: the system's trust, unless the options name roots of
 * their own or check no chain. No keychain and no trust setting is touched.
 *
 * What no test here shows, because it takes a real keychain, by hand on a Mac of your own:
 *  1. make a root and a server certificate it signs, for `localhost`, valid for at most 398 days; serve QUIC with it;
 *  2. a client with the default options is refused (`UntrustedBySystem`);
 *  3. in Keychain Access add the root to the login keychain and set "When using this certificate" to "Always Trust":
 *     a new client connects;
 *  4. set it to "Never Trust": a new client is refused. Delete the root again.
 */
class AppleAsksTheSystemsTrustTests {
    private val hash = CertificateHash.sha256(BufferFactory.deterministic().fromHexString("00".repeat(32))).fold({ it }, { error("$it") })

    private fun assertAsksTheSystem(options: QuicClientOptions): Unit =
        assertSame(appleSystemJudge, assertIs<PlatformChainTrust.AfterHandshake>(platformChainTrust(options)).judge)

    private fun assertCheckedInTheHandshake(options: QuicClientOptions): Unit =
        assertSame(PlatformChainTrust.InHandshake, platformChainTrust(options))

    @Test
    fun theDefaultOptionsAskTheSystem() = assertAsksTheSystem(QuicClientOptions.Default)

    @Test
    fun rootsOfTheCallersOwnAreCheckedInTheHandshake() =
        assertCheckedInTheHandshake(
            QuicClientOptions.Default.withCertificateCheck(
                CertificateCheck.Required.Default.withRoots(
                    TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
                ),
            ),
        )

    @Test
    fun aPinBesideTheChainLeavesTheChainToTheSystemAndAPinAloneAsksNobody() {
        assertAsksTheSystem(QuicClientOptions.Default.withSessionHashes(listOf(hash)))
        assertCheckedInTheHandshake(QuicClientOptions.Default.withCertificateCheck(CertificateCheck.ShortLivedCertificate.of(hash)))
    }

    @Test
    fun noCheckAskedForIsNoQuestionForTheSystem() =
        assertCheckedInTheHandshake(QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped))

    /**
     * A server whose certificate a list of roots vouches for and the system does not: `SSL_CERT_FILE` names the file
     * TLS libraries read in place of `/etc/ssl/cert.pem`, and here it holds the server's own certificate. The connect is refused, by the system.
     */
    @Test
    fun aServerOnlyTheFileOfRootsVouchesForIsRefusedByTheSystem() =
        recordedTest(timeout = 120.seconds) {
            AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleAsksTheSystemsTrustTests::class) {
                AppleSecTrustProbe.runningOnlyWhenSecTrustWorks(AppleAsksTheSystemsTrustTests::class) {
                    val certificate = AppleTestCerts.requireGenerated("localhost.crt")
                    val tls = QuicTlsConfig.of(pemIdentity(pathOf(certificate), pathOf(AppleTestCerts.requireGenerated("localhost.key"))))
                    val refused = withRootsFile(certificate) { withContext(Dispatchers.Default) { connectTo(tls) } }
                    val chain = assertIs<TrustFailure.Chain>(assertIs<Untrusted>(refused, "the system does not know this server").why)
                    assertIs<PeerCertificateRejection.UntrustedBySystem>(chain.rejection)
                }
            }
        }

    /**
     * The system's trust, asked as a server asks about a client (`ChainRole.Client`: the SSL policy of client authentication, which names no
     * host): the server's own authority vouches for its client, a stranger's chain is not trusted.
     */
    @Test
    fun theSystemJudgesAClientsChainBesideTheServersOwnAuthorities() =
        recordedTest(timeout = 90.seconds) {
            AppleSecTrustProbe.runningOnlyWhenSecTrustWorks(AppleAsksTheSystemsTrustTests::class) {
                withContext(Dispatchers.Default) {
                    val judge =
                        assertIs<SystemTrust.Judge>(systemTrust)
                            .over(listOf(TrustTestMaterial.OTHER_CERT), HostnameCheck.Skipped, ChainRole.Client)
                    assertIs<SystemTrustVerdict.Trusted>(
                        judge.judge("", chainOf(TrustTestMaterial.OTHER_CERT)),
                        "a client of the server's own root",
                    )
                    assertIs<SystemTrustVerdict.Untrusted>(judge.judge("", chainOf(TrustTestMaterial.NAMED_CERT)), "a stranger")
                }
            }
        }

    private fun chainOf(pem: String) =
        listOf(
            BufferFactory.managed().wrap(
                Base64.Mime.decode(pem.substringAfter("-----BEGIN CERTIFICATE-----").substringBefore("-----END CERTIFICATE-----")),
            ),
        )

    /** Why a connect to a server with [tls] had no connection; null when it had one. */
    private suspend fun connectTo(tls: QuicTlsConfig): Failure? =
        connectionScope {
            val listener = bindQuic(Quiche, BindTo.Ephemeral, ALPN, tls).getOrElse { throw AssertionError("nothing served: $it") }
            withContext(Dispatchers.Default) {
                val serving = launch { listener.serve { } }
                try {
                    connectQuic(
                        Quiche,
                        Dial("localhost", listener.port),
                        ALPN,
                        config = TransportConfig.Default.withConnectTimeout(60.seconds),
                    ) { }.fold({ null }, { it })
                } finally {
                    serving.cancel()
                }
            }
        }

    private inline fun <R> withRootsFile(
        path: String,
        block: () -> R,
    ): R {
        val before = getenv(ROOTS_FILE)?.toKString()
        setenv(ROOTS_FILE, path, 1)
        return try {
            block()
        } finally {
            if (before == null) unsetenv(ROOTS_FILE) else setenv(ROOTS_FILE, before, 1)
        }
    }

    private companion object {
        val ALPN = Alpn("test")
        const val ROOTS_FILE = "SSL_CERT_FILE"
    }
}

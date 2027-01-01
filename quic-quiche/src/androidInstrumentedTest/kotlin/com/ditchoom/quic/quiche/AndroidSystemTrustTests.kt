package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connectTcp
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.AskAsConscrypt
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ChainRole
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.SystemTrustVerdict
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * The platform's trust manager judges a server's chain by the test app's network security configuration (`res/xml/trust_test_config.xml`):
 * one row a rule, its verdict stated, for each transport.
 */
@RunWith(AndroidJUnit4::class)
class AndroidSystemTrustTests {
    private enum class Verdict { Trusted, Refused }

    /** The certificate a server presents: [stem].crt and [stem].key under `certs/trust`. */
    private enum class Server(
        val stem: String,
    ) {
        /** Under the root the names with trust anchors of their own name. */
        AppRoot("app"),

        /** Under a root the base configuration trusts. */
        DefaultRoot("base"),

        /** Under a root only a user added. */
        UserRoot("user"),
    }

    @Test
    fun anAnchorOfTheNameIsTrusted() = row("anchored.test", Server.AppRoot, Verdict.Trusted)

    @Test
    fun anAnchorOfAnotherNameIsNot() = row("plain.test", Server.AppRoot, Verdict.Refused)

    @Test
    fun aNameWithAPinSetTakesItsKey() = row("pin-right.test", Server.AppRoot, Verdict.Trusted)

    @Test
    fun aNameWithAPinSetTakesNoOtherKey() = row("pin-wrong.test", Server.DefaultRoot, Verdict.Refused)

    @Test
    fun aRootOfTheBaseConfigurationIsTrusted() = row("plain.test", Server.DefaultRoot, Verdict.Trusted)

    @Test
    fun aNameWithAnchorsOfItsOwnTakesThoseAlone() = row("anchored.test", Server.DefaultRoot, Verdict.Refused)

    @Test
    fun aCertificateThatDoesNotNameTheHostIsRefused() = row("not-in-the-certificate.test", Server.AppRoot, Verdict.Refused)

    @Test
    fun aRootTheUserAddedIsTrustedForTheNameThatAllowsIt() {
        assumeUserRoot()
        row("user-allowed.test", Server.UserRoot, Verdict.Trusted)
    }

    @Test
    fun aRootTheUserAddedIsRefusedByDefault() {
        assumeUserRoot()
        row("plain.test", Server.UserRoot, Verdict.Refused)
    }

    /** Conscrypt looks at the name before the chain, for TLS over TCP too: only a certificate that has the name is told to have no trusted issuer. */
    @Test
    fun anUntrustedChainIsToldAsSuchWhereTheCertificateHasTheName() {
        assertEquals(ChainFault.UntrustedIssuer, faultFor("plain.test"))
        assertEquals(ChainFault.NameMismatch, faultFor("localhost"))
    }

    private fun faultFor(name: String): ChainFault =
        recordedBlocking {
            val judge = (systemTrust as SystemTrust.Judge).over(emptyList(), HostnameCheck.Required, ChainRole.Server)
            val chain =
                certificates("app").map { certificate ->
                    val der = certificate.encoded
                    BufferFactory.managed().allocate(der.size.bytes).apply {
                        der.forEach { writeByte(it) }
                        resetForRead()
                    }
                }
            val refused = judge.judge(name, chain) as SystemTrustVerdict.Refused
            (refused.rejection as PeerCertificateRejection.ChainNotVerified).verdict.fault
        }

    /** A manager that is no `X509ExtendedTrustManager`, with the form that takes a server's name and without it. */
    @Test
    fun aPlainManagerIsAskedInTheFormItHas() {
        val asked = ArrayList<String>()
        val chain = certificates("app").toTypedArray()
        AskAsConscrypt.ask(PlainManager(asked), chain, "GENERIC", "anchored.test")
        AskAsConscrypt.ask(NamedManager(asked), chain, "GENERIC", "anchored.test")
        assertEquals(listOf("GENERIC", "GENERIC for anchored.test"), asked)
    }

    open class PlainManager(
        protected val asked: MutableList<String>,
    ) : X509TrustManager {
        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) {
            asked += authType
        }

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    class NamedManager(
        asked: MutableList<String>,
    ) : PlainManager(asked) {
        @Suppress("unused") // the platform finds it by its signature
        fun checkServerTrusted(
            chain: Array<X509Certificate>,
            authType: String,
            host: String,
        ): List<X509Certificate> {
            asked += "$authType for $host"
            return chain.toList()
        }
    }

    /** Only a person or a root shell can add one: `adb push user-root.crt /data/misc/user/0/cacerts-added/<subject hash>.0`. */
    private fun assumeUserRoot() {
        val root = certificates("user-root").single()
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val alias = store.getCertificateAlias(root).orEmpty()
        assumeTrue("user-root.crt is not among this device's user certificates", alias.startsWith("user:"))
    }

    private fun row(
        name: String,
        server: Server,
        expected: Verdict,
    ) = recordedBlocking {
        val told = listOf(overTcp(name, server), overQuic(name, server))
        assertEquals("TLS over TCP, then QUIC, $name", listOf(expected, expected), told)
    }

    private val config =
        TransportConfig.Default.withNameResolution(NameResolution.Via { Resolution.Resolved(listOf(IpAddress("127.0.0.1"))) })

    private fun verdictOf(outcome: Outcome<Unit, Failure>): Verdict =
        outcome.fold(
            { Verdict.Trusted },
            { failed ->
                val chain = (failed as? Untrusted)?.why as? TrustFailure.Chain
                // The platform refused the chain: neither a connect that failed for something else nor a check of another kind.
                check(chain?.rejection is PeerCertificateRejection.ChainNotVerified) { "$failed" }
                Verdict.Refused
            },
        )

    private suspend fun overTcp(
        name: String,
        server: Server,
    ): Verdict {
        val here = InetAddress.getByName("127.0.0.1")
        val listening = contextOf(server).serverSocketFactory.createServerSocket(0, 1, here) as SSLServerSocket
        val serving =
            thread {
                // A client that refuses the certificate ends the handshake with an alert, which is its answer and not this thread's.
                // swallowed-cause-ok: the client's own verdict is what the row asserts
                runCatching { (listening.accept() as SSLSocket).use { it.startHandshake().also { _ -> it.inputStream.read() } } }
            }
        try {
            return verdictOf(connectTcp(Dial(name, listening.localPort), TlsConfig.Default, config = config) { })
        } finally {
            listening.close()
            serving.join()
        }
    }

    private suspend fun overQuic(
        name: String,
        server: Server,
    ): Verdict {
        val files = "trust/${server.stem}"
        val identity =
            QuicTlsConfig.of(
                pemIdentity(pathOf(AndroidTestCerts.path("$files.crt")), pathOf(AndroidTestCerts.path("$files.key"))),
            )
        val verdict =
            bindQuic(Quiche, BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), ALPN, identity) {
                val listener = this
                coroutineScope {
                    val serving = launch { listener.serve { } }
                    try {
                        verdictOf(
                            connectQuic(
                                Quiche,
                                Dial(name, listener.port),
                                ALPN,
                                QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Required.Default),
                                config,
                            ) { },
                        )
                    } finally {
                        serving.cancel()
                    }
                }
            }
        return verdict.fold({ it }, { error("no listener: $it") })
    }

    private fun contextOf(server: Server): SSLContext {
        val key =
            Base64.getMimeDecoder().decode(
                text("${server.stem}.key").lineSequence().filterNot { it.startsWith("-----") }.joinToString(""),
            )
        val password = CharArray(0)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        store.setKeyEntry(
            "server",
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(key)),
            password,
            certificates(server.stem).toTypedArray(),
        )
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    private fun certificates(stem: String): List<X509Certificate> =
        CertificateFactory.getInstance("X.509").generateCertificates(text("$stem.crt").byteInputStream()).map { it as X509Certificate }

    private fun text(file: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("certs/trust/$file")) { "certs/trust/$file is not in the test APK" }
            .use { it.readBytes().decodeToString() }

    private companion object {
        val ALPN = Alpn("test")
    }
}

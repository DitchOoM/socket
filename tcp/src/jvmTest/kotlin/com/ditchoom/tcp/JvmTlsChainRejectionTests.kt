package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.DeadlineMeter
import com.ditchoom.testkit.metered
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedCertificate
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.Untrusted
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A chain JSSE refuses is reported as [PeerCertificateRejection.ChainNotVerified] with the portable fault, the trust
 * store read and the chain presented, as Linux and Apple do, not as a bare `SSLHandshakeFailedException`.
 */
class JvmTlsChainRejectionTests {
    /** The library's own deadlines this test armed on the real clock: none may have used over half of itself (a slow machine fails it, not a fast one). */
    private val deadlines = DeadlineMeter()

    @AfterTest
    fun noDeadlineOfTheLibraryUsedOverHalfOfItself() = deadlines.assertWithin("JvmTlsChainRejectionTests")

    @Test
    fun anUntrustedSelfSignedChainNamesTheCacertsAndTheChain() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                val refused =
                    assertIs<Untrusted>(
                        dialFailure(
                            "127.0.0.1",
                            server.port,
                            TransportConfig.Default
                                .leaked()
                                .metered(deadlines)
                                .withConnectTimeout(10.seconds),
                            tls = TlsConfig.Default,
                        ),
                    )
                val chain =
                    assertIs<PeerCertificateRejection.ChainNotVerified>(
                        assertIs<TrustFailure.Chain>(refused.why, "${refused.why}").rejection,
                        "${refused.why}",
                    )
                assertEquals("127.0.0.1", chain.serverName)
                assertEquals(ChainFault.UntrustedIssuer, chain.verdict.fault, chain.description)
                assertIs<PlatformVerifyError.CertPath>(chain.verdict.platformError, chain.description)
                val store = assertIs<TrustStoreUsed.KeyStoreFile>(chain.trustStore, chain.trustStore.description)
                assertTrue(store.file.text.endsWith("cacerts"), store.description)
                assertTrue(store.roots > 0, store.description)
                val presented = assertIs<PresentedChain.Certificates>(chain.chain, chain.chain.description)
                assertEquals(listOf(PresentedCertificate("CN=localhost", "CN=localhost")), presented.certificates)
            } finally {
                server.close()
            }
        }

    @Test
    fun anExpiredLeafNamesTheFaultAndTheConfiguredTrustStore() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val dir = Files.createTempDirectory("expired-chain").toFile()
            val pki = ExpiredLeafPki(dir)
            val previous = System.getProperty("javax.net.ssl.trustStore")
            val previousPassword = System.getProperty("javax.net.ssl.trustStorePassword")
            val server = pki.serve()
            System.setProperty("javax.net.ssl.trustStore", pki.trustStore.path)
            System.setProperty("javax.net.ssl.trustStorePassword", ExpiredLeafPki.PASSWORD)
            try {
                val refused =
                    assertIs<Untrusted>(
                        dialFailure(
                            "127.0.0.1",
                            server.port,
                            TransportConfig.Default
                                .leaked()
                                .metered(deadlines)
                                .withConnectTimeout(10.seconds),
                            tls = TlsConfig.Default,
                        ),
                    )
                val chain =
                    assertIs<PeerCertificateRejection.ChainNotVerified>(
                        assertIs<TrustFailure.Chain>(refused.why, "${refused.why}").rejection,
                        "${refused.why}",
                    )
                assertEquals(ChainFault.Expired, chain.verdict.fault, chain.description)
                val store = assertIs<TrustStoreUsed.KeyStoreFile>(chain.trustStore, chain.trustStore.description)
                assertEquals(pki.trustStore.path, store.file.text)
                assertEquals(1, store.roots)
                val presented = assertIs<PresentedChain.Certificates>(chain.chain, chain.chain.description)
                assertEquals(listOf("CN=localhost"), presented.certificates.map { it.subject }.take(1))
                assertEquals("CN=TestCA", presented.certificates.first().issuer)
            } finally {
                server.close()
                restore("javax.net.ssl.trustStore", previous)
                restore("javax.net.ssl.trustStorePassword", previousPassword)
                dir.deleteRecursively()
            }
        }

    private fun restore(
        key: String,
        value: String?,
    ) {
        if (value == null) System.clearProperty(key) else System.setProperty(key, value)
    }
}

/** A CA and a leaf for `127.0.0.1` the CA signed with a validity that ended in 2020, built with the JDK's own keytool. */
private class ExpiredLeafPki(
    private val dir: File,
) {
    val trustStore = File(dir, "trust.p12")
    private val leafStore = File(dir, "leaf.p12")

    init {
        keytool(
            "-genkeypair",
            "-alias",
            "ca",
            "-keyalg",
            "EC",
            "-groupname",
            "secp256r1",
            "-dname",
            "CN=TestCA",
            "-ext",
            "bc:c",
            "-validity",
            "3650",
            "-keystore",
            "ca.p12",
        )
        keytool(
            "-genkeypair",
            "-alias",
            "leaf",
            "-keyalg",
            "EC",
            "-groupname",
            "secp256r1",
            "-dname",
            "CN=localhost",
            "-validity",
            "30",
            "-keystore",
            "leaf.p12",
        )
        val csr = keytool("-certreq", "-alias", "leaf", "-keystore", "leaf.p12", "-rfc")
        File(dir, "leaf.csr").writeText(csr)
        val signed =
            keytool(
                "-gencert",
                "-alias",
                "ca",
                "-keystore",
                "ca.p12",
                "-infile",
                "leaf.csr",
                "-rfc",
                "-startdate",
                "2020/01/01 00:00:00",
                "-validity",
                "30",
                "-ext",
                "san=ip:127.0.0.1",
            )
        File(dir, "leaf.pem").writeText(signed)
        File(dir, "ca.pem").writeText(keytool("-exportcert", "-alias", "ca", "-keystore", "ca.p12", "-rfc"))
        keytool("-importcert", "-alias", "ca", "-file", "ca.pem", "-noprompt", "-keystore", "trust.p12")
        keytool("-importcert", "-alias", "ca", "-file", "ca.pem", "-noprompt", "-keystore", "leaf.p12")
        keytool("-importcert", "-alias", "leaf", "-file", "leaf.pem", "-noprompt", "-keystore", "leaf.p12")
    }

    fun serve(): AlpnTlsServer {
        val keyStore = KeyStore.getInstance("PKCS12").apply { leafStore.inputStream().use { load(it, PASSWORD.toCharArray()) } }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, PASSWORD.toCharArray()) }
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val listener = context.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        thread(isDaemon = true, name = "expired-leaf-server") {
            while (!listener.isClosed) {
                val peer = runCatching { listener.accept() as SSLSocket }.getOrNull() ?: break
                runCatching { peer.use { it.startHandshake() } }
            }
        }
        return object : AlpnTlsServer {
            override val port: Int = listener.localPort

            override suspend fun close() = listener.close()
        }
    }

    private fun keytool(vararg args: String): String {
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val common = listOf("-storepass", PASSWORD, "-keypass", PASSWORD, "-storetype", "PKCS12")
        val process = ProcessBuilder(listOf(keytool) + args.toList() + common).directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "keytool ${args.toList()} failed: $output" }
        return output
    }

    companion object {
        const val PASSWORD = "changeit"
    }
}

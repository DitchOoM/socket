package com.ditchoom.tcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.SocketException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * An app that has told `HttpsURLConnection` to accept any name has told Android's TLS too, whose check of the name asks that verifier. A
 * connection of ours still holds the certificate to the name; one that wants no check says so itself. The device's own engine, trust manager and
 * network security configuration (`names_test_config.xml`), over loopback.
 */
@RunWith(AndroidJUnit4::class)
class ProcessWideNameCheckInstrumentedTest {
    @Test
    fun anotherNameIsRefusedWhateverTheProcessAccepts() =
        acceptingAnyName {
            serving { port ->
                assertEquals(Unit, dial("names.test", port, TlsConfig.Default).orFail())
                val refused = assertIs<Untrusted>(dial("other.names.test", port, TlsConfig.Default).failure())
                val why = assertIs<PeerCertificateRejection.ChainNotVerified>(assertIs<TrustFailure.Chain>(refused.why).rejection)
                assertEquals(ChainFault.NameMismatch, why.verdict.fault)
                assertTrue(why.description, "other.names.test" in why.description && "*.wild.test" in why.description)
                // Again: nothing of the refused handshake is resumed into an open connection.
                assertIs<Untrusted>(dial("other.names.test", port, TlsConfig.Default).failure())
            }
        }

    @Test
    fun aConnectionThatAsksForNoNameHasNone() =
        serving { port ->
            val chainOnly =
                TlsConfig.Default.withCertificateCheck(
                    CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped),
                )
            assertEquals(Unit, dial("other.names.test", port, chainOnly).orFail())
            assertEquals(Unit, dial("other.names.test", port, TlsConfig.Insecure).orFail())
        }

    private suspend fun dial(
        host: String,
        port: Int,
        tls: TlsConfig,
    ): Outcome<Unit, Failure> = connectTcp(loopbackDialAs(host, port), anyNameIsLoopback(tls)) { }

    private fun Outcome<Unit, Failure>.orFail() = fold({ it }, { fail("not connected: $it") })

    private fun Outcome<Unit, Failure>.failure(): Failure = fold({ fail("connected") }, { it })

    private fun acceptingAnyName(block: () -> Unit) {
        val before = HttpsURLConnection.getDefaultHostnameVerifier()
        HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        try {
            block()
        } finally {
            HttpsURLConnection.setDefaultHostnameVerifier(before)
        }
    }

    /** A TLS server on loopback with the certificate of [TlsNamesFixtures.NAMES]. */
    private fun serving(block: suspend (Int) -> Unit) {
        val listener = context().serverSocketFactory.createServerSocket(0, 50, loopbackV4()) as SSLServerSocket
        thread(isDaemon = true, name = "names-tls-server") {
            while (true) {
                val peer =
                    try {
                        listener.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    }
                try {
                    peer.use {
                        it.startHandshake()
                        while (it.inputStream.read() >= 0) Unit
                    }
                    // swallowed-cause-ok: the client refused or left; the test asserts on its side
                } catch (_: Exception) {
                }
            }
        }
        listener.use { runBlocking { block(it.localPort) } }
    }

    private fun context(): SSLContext {
        val password = "names".toCharArray()
        val body =
            TlsNamesFixtures.NAMES.key
                .lines()
                .filterNot { it.startsWith("-----") }
                .joinToString("")
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(body)))
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(TlsNamesFixtures.NAMES.certificate.byteInputStream())
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("server", key, password, arrayOf(certificate))
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }
}

@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Clocks
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import org.conscrypt.Conscrypt
import java.security.Security
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A process may have a hostname verifier of its own that accepts any name. No connection of ours follows it: each says itself, by its
 * [CertificateCheck], whether the name is checked. The JDK's TLS never asks that verifier; Android's does, and is here as Conscrypt, engine and
 * trust manager, whose default verifier is what `HttpsURLConnection`'s is on a device.
 */
class ProcessWideNameCheckTests {
    private val required = CertificateCheck.Required.Default
    private val chainOnly = CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)

    @Test
    fun theJdksTlsRefusesAnotherNameWhateverTheProcessAccepts() =
        acceptingAnyName {
            refusesAnotherName { TlsClientContexts(Clocks.System.wall) }
        }

    @Test
    fun androidsTlsRefusesAnotherNameWhateverTheProcessAccepts() =
        acceptingAnyName { withAndroidsTrustManager { refusesAnotherName(::androidsContexts) } }

    /** That the process's verifier is what Android's own check asks: without ours the name would pass. */
    @Test
    fun androidsOwnCheckFollowsTheProcess() =
        withAndroidsTrustManager {
            val refusing = Conscrypt.wrapHostnameVerifier { _, _ -> false }
            withConscryptsVerifier(refusing) {
                assertIs<HandshakeVerdict.CertificateRefused>(verdict("names.test", required, ::androidsContexts))
            }
        }

    private fun refusesAnotherName(contexts: () -> TlsClientContexts) {
        for (host in listOf("other.test", "a.b.wild.test", "192.0.2.2")) {
            val refused = assertIs<HandshakeVerdict.CertificateRefused>(verdict(host, required, contexts), host)
            assertEquals(ChainFault.NameMismatch, refused.fault, host)
            assertContains(refused.said, host)
        }
        for (host in listOf("names.test", "a.wild.test", "192.0.2.1")) {
            assertIs<HandshakeVerdict.Established>(verdict(host, required, contexts), host)
        }
        for (check in listOf(chainOnly, CertificateCheck.Skipped)) {
            assertIs<HandshakeVerdict.Established>(verdict("other.test", check, contexts), "$check")
        }
    }

    /** The names the certificate has are told with the one asked for. */
    @Test
    fun theRefusalTellsBothNames() =
        acceptingAnyName {
            withAndroidsTrustManager {
                val refused = assertIs<HandshakeVerdict.CertificateRefused>(verdict("other.test", required, ::androidsContexts))
                for (name in listOf("other.test", "names.test", "*.wild.test", "192.0.2.1")) assertContains(refused.said, name)
            }
        }

    private fun verdict(
        host: String,
        check: CertificateCheck,
        contexts: () -> TlsClientContexts,
    ) = HandshakeRig.run(HandshakeInput(host, check, contexts = contexts))

    private fun androidsContexts() = TlsClientContexts(Clocks.System.wall) { SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()) }

    /** The process accepts any name, as `HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }` in an app says; put back after [block]. */
    private fun acceptingAnyName(block: () -> Unit) {
        val before = HttpsURLConnection.getDefaultHostnameVerifier()
        HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        try {
            // On a device Conscrypt reads HttpsURLConnection's; off one it has a default of its own.
            withConscryptsVerifier(Conscrypt.wrapHostnameVerifier { _, _ -> true }, block)
        } finally {
            HttpsURLConnection.setDefaultHostnameVerifier(before)
        }
    }

    private fun withConscryptsVerifier(
        verifier: org.conscrypt.ConscryptHostnameVerifier,
        block: () -> Unit,
    ) {
        Conscrypt.setDefaultHostnameVerifier(verifier)
        try {
            block()
        } finally {
            Conscrypt.setDefaultHostnameVerifier(null)
        }
    }

    /** The process's default trust manager is Conscrypt's, as on Android. */
    private fun withAndroidsTrustManager(block: () -> Unit) {
        val provider =
            Conscrypt
                .newProviderBuilder()
                .setName(PROVIDER)
                .provideTrustManager(true)
                .build()
        Security.insertProviderAt(provider, 1)
        try {
            block()
        } finally {
            Security.removeProvider(PROVIDER)
        }
    }

    private companion object {
        const val PROVIDER = "AndroidsTrustManager"
    }
}

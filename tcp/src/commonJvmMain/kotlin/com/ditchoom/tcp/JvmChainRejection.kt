package com.ditchoom.tcp

import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PresentedCertificate
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.chainVerdictOf
import java.io.File
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.security.auth.x500.X500Principal

/**
 * The platform's own trust manager, reporting the chain it refused: JSSE throws the verdict but not the chain, and a
 * refused handshake has no session to read it from. The refusal itself carries it ([RefusedChain]), because the manager
 * is every connection's. Every check is the delegate's, hostname checks included.
 */
internal class ChainReportingTrustManager(
    private val delegate: X509ExtendedTrustManager,
) : X509ExtendedTrustManager() {
    private inline fun reporting(
        chain: Array<out X509Certificate>?,
        check: () -> Unit,
    ) = try {
        check()
    } catch (e: GeneralSecurityException) {
        if (chain != null) e.addSuppressed(RefusedChain(chain))
        throw e
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?,
    ) = reporting(chain) { delegate.checkServerTrusted(chain, authType, socket) }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?,
    ) = reporting(chain) { delegate.checkServerTrusted(chain, authType, engine) }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ) = reporting(chain) { delegate.checkServerTrusted(chain, authType) }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?,
    ) = reporting(chain) { delegate.checkClientTrusted(chain, authType, socket) }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?,
    ) = reporting(chain) { delegate.checkClientTrusted(chain, authType, engine) }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ) = reporting(chain) { delegate.checkClientTrusted(chain, authType) }

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
}

/** The chain a trust manager refused, suppressed in its refusal. */
private class RefusedChain(
    val chain: Array<out X509Certificate>,
) : Exception("the refused chain", null, false, false) {
    fun presented() =
        PresentedChain.Certificates(chain.map { PresentedCertificate(it.subjectX500Principal.name(), it.issuerX500Principal.name()) })
}

private fun X500Principal.name(): String = getName(X500Principal.RFC2253)

/** JSSE's certificate failures as [PeerCertificateRejection.ChainNotVerified], or null when [failure] is not one. */
internal object JvmChainRejection {
    fun of(
        failure: Throwable,
        serverName: String,
        trustStore: TrustStoreUsed? = null,
    ): PeerCertificateRejection.ChainNotVerified? {
        val causes = generateSequence(failure) { it.cause?.takeIf { next -> next !== it } }.take(MAX_CAUSES).toList()
        if (causes.none { it is CertPathValidatorException || it is CertPathBuilderException || it is CertificateException }) return null
        val presented =
            causes.firstNotNullOfOrNull { it.suppressed.firstNotNullOfOrNull { refused -> (refused as? RefusedChain)?.presented() } }
                ?: PresentedChain.NotReported
        return PeerCertificateRejection.ChainNotVerified(serverName, chainVerdictOf(failure), trustStore ?: trustStore(), presented)
    }

    /** The key store JSSE's default trust manager reads: `javax.net.ssl.trustStore`, else the JDK's `jssecacerts` / `cacerts`, else the OS's. */
    private fun trustStore(): TrustStoreUsed {
        val configured = System.getProperty("javax.net.ssl.trustStore")?.takeIf { it.isNotEmpty() && it != "NONE" }
        val file = configured?.let(::File) ?: jdkTrustFile() ?: return TrustStoreUsed.SystemAnchors
        val password = (System.getProperty("javax.net.ssl.trustStorePassword") ?: "changeit").toCharArray()
        return try {
            // Not KeyStore.getInstance(File, char[]): that is Android API 33, and a NoSuchMethodError is no Exception.
            val store = KeyStore.getInstance(KeyStore.getDefaultType())
            file.inputStream().use { store.load(it, password) }
            TrustStoreUsed.KeyStoreFile(file.path, store.size())
        } catch (e: Exception) {
            TrustStoreUsed.UnreadableKeyStoreFile(file.path)
        }
    }

    private fun jdkTrustFile(): File? {
        val home = System.getProperty("java.home") ?: return null
        return listOf("jssecacerts", "cacerts").map { File(home, "lib/security/$it") }.firstOrNull { it.isFile }
    }

    private const val MAX_CAUSES = 16
}

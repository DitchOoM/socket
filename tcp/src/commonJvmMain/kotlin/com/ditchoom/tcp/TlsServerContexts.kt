package com.ditchoom.tcp

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.TrustedRoots
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/** What a bound TLS server shares between its connections: its [SSLContext] (and so its session cache) and the protocols it enables. */
internal class JvmServerTls(
    val config: TlsServerConfig,
    val context: SSLContext,
    val protocols: Array<String>,
) {
    /** The roots a client certificate is checked against when the application named them; null for the platform's own (JSSE's default manager). */
    val clientTrust: TrustStoreUsed? =
        when (
            val roots =
                when (val auth = config.clientAuth) {
                    ClientAuth.None -> null
                    is ClientAuth.Optional -> auth.trust
                    is ClientAuth.Required -> auth.trust
                }
        ) {
            null, TrustedRoots.System -> null
            is TrustedRoots.Only -> TrustStoreUsed.SuppliedAnchors
            is TrustedRoots.SystemAnd -> TrustStoreUsed.SystemAndSupplied
        }
}

/** Builds a [JvmServerTls] from a [TlsServerConfig]. Blocks (key parsing, the trust store, entropy): not for the caller's thread. */
internal object TlsServerContexts {
    fun of(config: TlsServerConfig): JvmServerTls {
        val context =
            try {
                SSLContext.getInstance("TLSv1.3")
            } catch (e: GeneralSecurityException) {
                SSLContext.getInstance("TLSv1.2")
            }
        context.init(TlsIdentityKeys.keyManagers(config.identity), trustManagers(config.clientAuth), seededRandom())
        val wanted = jsseProtocolsFrom(config.minimumVersion)
        val supported = context.supportedSSLParameters.protocols.toSet()
        val protocols = wanted.filter { it in supported }.toTypedArray()
        if (protocols.isEmpty()) throw TransportException(TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ServerTlsUnsupported))
        return JvmServerTls(config, context, protocols)
    }

    private fun trustManagers(auth: ClientAuth): Array<TrustManager>? =
        when (auth) {
            ClientAuth.None -> null
            is ClientAuth.Optional -> trust(auth.trust)
            is ClientAuth.Required -> trust(auth.trust)
        }

    @OptIn(InsecureTlsApi::class)
    private fun trust(roots: TrustedRoots): Array<TrustManager> {
        val factory = managersOver(roots)
        val extended = factory.trustManagers.firstOrNull { it is X509ExtendedTrustManager } as X509ExtendedTrustManager?
        // The reporting wrapper carries the refused chain for the typed rejection; any other manager is used as it is.
        return arrayOf(extended?.let { ChainReportingTrustManager(it, HostnameCheck.Skipped) } ?: factory.trustManagers.first())
    }

    private fun managersOver(roots: TrustedRoots): TrustManagerFactory =
        when (roots) {
            TrustedRoots.System -> managersOver { init(null as KeyStore?) }
            is TrustedRoots.Only -> managersOver { init(storeOf(certificatesIn(roots.certificates))) }
            // One store of both, so one manager judges with either's roots.
            is TrustedRoots.SystemAnd -> {
                val system =
                    managersOver {
                        init(null as KeyStore?)
                    }.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.asList() }
                managersOver { init(storeOf(system + certificatesIn(roots.certificates))) }
            }
        }

    private inline fun managersOver(roots: TrustManagerFactory.() -> Unit): TrustManagerFactory =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply(roots)

    private fun certificatesIn(pems: List<String>) =
        TlsIdentityKeys.certificates(pems.joinToString("").toReadBuffer()).filterIsInstance<X509Certificate>()

    private fun storeOf(authorities: List<X509Certificate>): KeyStore =
        KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            authorities.forEachIndexed { i, authority -> setCertificateEntry("root$i", authority) }
        }
}

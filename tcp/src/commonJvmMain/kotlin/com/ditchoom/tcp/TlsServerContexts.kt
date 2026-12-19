package com.ditchoom.tcp

import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.MinimumTlsVersion
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

/** What a bound TLS server shares between its connections: its [SSLContext] (and so its session cache) and the protocols it enables. */
internal class JvmServerTls(
    val config: TlsServerConfig,
    val context: SSLContext,
    val protocols: Array<String>,
) {
    /** The roots a client certificate is checked against when the application named them; null for the platform's own (JSSE's default manager). */
    val clientTrust: TrustStoreUsed? =
        when (val auth = config.clientAuth) {
            ClientAuth.None -> null
            is ClientAuth.Optional -> if (auth.trust is ClientTrust.Anchors) TrustStoreUsed.SuppliedAnchors else null
            is ClientAuth.Required -> if (auth.trust is ClientTrust.Anchors) TrustStoreUsed.SuppliedAnchors else null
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
        val wanted =
            when (config.minimumVersion) {
                MinimumTlsVersion.Tls12 -> listOf("TLSv1.3", "TLSv1.2")
                MinimumTlsVersion.Tls13 -> listOf("TLSv1.3")
            }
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

    private fun trust(trust: ClientTrust): Array<TrustManager> {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        when (trust) {
            ClientTrust.System -> factory.init(null as KeyStore?)
            is ClientTrust.Anchors ->
                factory.init(
                    KeyStore.getInstance("PKCS12").apply {
                        load(null, null)
                        TlsIdentityKeys.certificates(trust.pem).forEachIndexed { i, cert -> setCertificateEntry("anchor$i", cert) }
                    },
                )
        }
        val extended = factory.trustManagers.firstOrNull { it is X509ExtendedTrustManager } as X509ExtendedTrustManager?
        // The reporting wrapper carries the refused chain for the typed rejection; any other manager is used as it is.
        return arrayOf(extended?.let { ChainReportingTrustManager(it) } ?: factory.trustManagers.first())
    }
}

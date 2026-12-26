package com.ditchoom.http.okhttp

import okhttp3.Cache
import okhttp3.CertificatePinner
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Proxy
import java.security.KeyStore
import java.security.Security
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * A setting of the app's OkHttp client that decides who is talked to, what is trusted or what is sent, and that the HTTP client cannot
 * carry out: a client or a call that has one is refused, because leaving it out would go unseen. Tuning (pool, connect timeout, pings,
 * fast fallback) is not here: it changes when an answer comes, not which one.
 */
internal enum class NotCarried(
    private val setting: String,
    private val instead: String,
) {
    Pins("certificatePinner", "the HTTP client has no pins; keep calls that need them on the OkHttp client as it is"),
    Verifier("hostnameVerifier", "the HTTP client checks the certificate's name itself (HttpSettings.withTls)"),
    Trust(
        "sslSocketFactory with its trust manager",
        "the HTTP client trusts what the platform trusts; a client certificate goes in HttpSettings.withTls(TlsConfig.withClientIdentity)",
    ),
    TlsVersions("connectionSpecs", "only ConnectionSpec.MODERN_TLS and ConnectionSpec.CLEARTEXT are carried out"),
    FixedProxy("proxy", "the HTTP client connects directly (Proxy.NO_PROXY is carried out)"),
    Names("dns", "the HTTP client resolves names itself (the resolver of its TransportConfig)"),
    Sockets("socketFactory", "the HTTP client opens its own sockets"),
    OnTheWire(
        "networkInterceptors",
        "there is no OkHttp connection for them to see, so tracing that adds one (OpenTelemetry, Datadog) is refused too; " +
            "an application interceptor runs, and the app can use its OkHttp client without over() for calls that need them",
    ),
    Stored("cache", "OkHttp's cache is below the application interceptors"),
    ;

    override fun toString(): String = "$setting ($instead)"
}

/** [over] was given an OkHttp client whose [settings] would be lost. */
internal class SettingsNotCarried(
    private val settings: List<NotCarried>,
) : IllegalArgumentException() {
    override val message: String
        get() = "over(http) does not leave out what this OkHttpClient is set to: ${settings.joinToString("; ")}"
}

/** [over] was given a subclass of [OkHttpClient]: what it overrides, `newCall` above all, would be lost. */
internal class SubclassNotCarried(
    private val type: Class<*>,
) : IllegalArgumentException() {
    override val message: String
        get() =
            "over(http) cannot take ${type.name}, a subclass of OkHttpClient: its newCall would be lost; " +
                "use an OkHttpClient.Builder().build() and keep the logic in an interceptor"
}

/** An interceptor, or the builder of the adapted client, gave a call [settings] that would be lost. Nothing was sent. */
internal class CallSettingsNotCarried(
    settings: List<NotCarried>,
) : IOException("not sent, because the HTTP client cannot do what this call is set to: ${settings.joinToString("; ")}")

/** The schemes the app's `connectionSpecs` allow. */
internal enum class Schemes { HttpAndHttps, HttpsOnly, HttpOnly }

/**
 * What TLS the client's own `https` calls use, as far as OkHttp says it. The two objects OkHttp keeps for it, a socket factory and a trust
 * manager, are one state and never two: a pair, none, or [Unpaired], which is never carried out.
 */
private sealed interface TlsSetting {
    /** No TLS at all: every connection spec is cleartext. */
    object None : TlsSetting

    class By(
        val sockets: SSLSocketFactory,
        val trust: X509TrustManager,
    ) : TlsSetting {
        fun isSameAs(other: TlsSetting): Boolean = other is By && other.sockets === sockets && other.trust === trust
    }

    /** A socket factory without the trust manager that goes with it, or the other way round: what is trusted cannot be seen. */
    object Unpaired : TlsSetting

    companion object {
        fun of(
            sockets: SSLSocketFactory?,
            trust: X509TrustManager?,
        ): TlsSetting =
            when {
                sockets != null && trust != null -> By(sockets, trust)
                sockets == null && trust == null -> None
                else -> Unpaired
            }
    }
}

private fun tlsOf(chain: Interceptor.Chain): TlsSetting = TlsSetting.of(chain.sslSocketFactoryOrNull, chain.x509TrustManagerOrNull)

private fun tlsOf(client: OkHttpClient): TlsSetting {
    // Without a TLS spec OkHttp has no socket factory, and throws for the question.
    if (client.connectionSpecs.none { it.isTls }) return TlsSetting.None
    return TlsSetting.of(client.sslSocketFactory, client.x509TrustManager)
}

/**
 * An OkHttp client's settings as they were when [over] took it, all of which the HTTP client carries out. OkHttp has no question "was this
 * set?", so each is compared with what OkHttp itself puts there:
 *
 * - pins, cache, proxy, network interceptors: there are none (a proxy that is `DIRECT` is one the HTTP client carries out).
 * - verifier, DNS, socket factory: the very object a client built with no settings has.
 * - TLS: OkHttp makes a trust manager and a socket factory anew for each client, so no object says it is the default. The trust manager
 *   is the platform's when it is the same object (Android has one for the app), or of the same class with the same roots. The factory is
 *   the platform's when its class is one that a TLS provider of this process makes. An app's own class, or other roots, is neither.
 *
 * What cannot be seen from outside a platform's own objects is a client certificate, or a revocation check, put into an `SSLContext` with
 * the platform's roots: no public function of the JDK or of Android tells. The documentation says so.
 */
internal class CarriedSettings private constructor(
    private val untouched: OkHttpClient,
    private val tls: TlsSetting,
    val schemes: Schemes,
) {
    /** Refuses a call that [chain] gives a setting the HTTP client cannot carry out. */
    fun verify(chain: Interceptor.Chain) {
        val now = tlsOf(chain)
        val refused =
            refusals(
                untouched,
                chain.certificatePinner,
                chain.hostnameVerifier,
                chain.dns,
                chain.socketFactory,
                listOfNotNull(chain.proxy),
                listOfNotNull(chain.cache),
            ) +
                if (isNotCarried(now)) listOf(NotCarried.Trust) else emptyList()
        if (refused.isNotEmpty()) throw CallSettingsNotCarried(refused)
    }

    /** Whether the TLS a call has now is other than the client's, or one that cannot be told from outside. */
    private fun isNotCarried(now: TlsSetting): Boolean =
        when (now) {
            // The client had TLS and the call has none, or the other way round: the call is not the one the app set up.
            TlsSetting.None -> tls !is TlsSetting.None
            TlsSetting.Unpaired -> true
            is TlsSetting.By -> !now.isSameAs(tls) && !isPlatforms(now)
        }

    companion object {
        /** The settings of [client], or [SettingsNotCarried]. */
        fun of(client: OkHttpClient): CarriedSettings {
            // Made without TLS, so that it costs no trust store.
            val untouched = OkHttpClient.Builder().connectionSpecs(listOf(ConnectionSpec.CLEARTEXT)).build()
            val specs = client.connectionSpecs
            val tls = tlsOf(client)
            val refused =
                buildList {
                    addAll(
                        refusals(
                            untouched,
                            client.certificatePinner,
                            client.hostnameVerifier,
                            client.dns,
                            client.socketFactory,
                            listOfNotNull(client.proxy),
                            listOfNotNull(client.cache),
                        ),
                    )
                    if (client.networkInterceptors.isNotEmpty()) add(NotCarried.OnTheWire)
                    if (specs.any { it != ConnectionSpec.MODERN_TLS && it != ConnectionSpec.CLEARTEXT }) add(NotCarried.TlsVersions)
                    when (tls) {
                        TlsSetting.None -> Unit
                        TlsSetting.Unpaired -> add(NotCarried.Trust)
                        is TlsSetting.By -> if (!isPlatforms(tls)) add(NotCarried.Trust)
                    }
                }
            if (refused.isNotEmpty()) throw SettingsNotCarried(refused)
            val schemes =
                when {
                    specs.none { it.isTls } -> Schemes.HttpOnly
                    ConnectionSpec.CLEARTEXT in specs -> Schemes.HttpAndHttps
                    else -> Schemes.HttpsOnly
                }
            return CarriedSettings(untouched, tls, schemes)
        }

        private fun refusals(
            untouched: OkHttpClient,
            pins: CertificatePinner,
            verifier: HostnameVerifier,
            dns: Dns,
            sockets: SocketFactory,
            proxies: List<Proxy>,
            caches: List<Cache>,
        ): List<NotCarried> =
            buildList {
                if (pins.pins.isNotEmpty()) add(NotCarried.Pins)
                if (verifier !== untouched.hostnameVerifier) add(NotCarried.Verifier)
                if (dns !== untouched.dns) add(NotCarried.Names)
                if (sockets !== untouched.socketFactory) add(NotCarried.Sockets)
                if (proxies.any { it.type() != Proxy.Type.DIRECT }) add(NotCarried.FixedProxy)
                if (caches.isNotEmpty()) add(NotCarried.Stored)
            }

        private fun isPlatforms(tls: TlsSetting.By): Boolean {
            val trust = platformTrust()
            return trust.any { it === tls.trust || hasSameRoots(it, tls.trust) } && isFromAProvider(tls.sockets, trust)
        }

        private fun hasSameRoots(
            platform: TrustManager,
            given: X509TrustManager,
        ): Boolean =
            platform is X509TrustManager &&
                platform.javaClass === given.javaClass &&
                platform.acceptedIssuers.toSet() == given.acceptedIssuers.toSet()

        /** What OkHttp asks for when the app gives no trust manager. */
        private fun platformTrust(): List<TrustManager> {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.toList()
        }

        /**
         * Whether [sockets] is of a class that one of this process's TLS providers makes, and enables the protocols that the provider's own
         * factory does (an `SSLContext("TLSv1.2")` does not); the first is what OkHttp asks.
         */
        private fun isFromAProvider(
            sockets: SSLSocketFactory,
            trust: List<TrustManager>,
        ): Boolean =
            Security.getProviders("SSLContext.TLS").orEmpty().any { provider ->
                val context = SSLContext.getInstance("TLS", provider)
                context.init(null, trust.toTypedArray(), null)
                val platform = context.socketFactory
                platform.javaClass === sockets.javaClass && enabledProtocols(platform) == enabledProtocols(sockets)
            }

        private fun enabledProtocols(sockets: SSLSocketFactory): Set<String> =
            sockets.createSocket().use { (it as SSLSocket).enabledProtocols.toSet() }
    }
}

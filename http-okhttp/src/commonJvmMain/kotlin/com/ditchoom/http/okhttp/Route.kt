package com.ditchoom.http.okhttp

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import java.io.IOException
import java.net.Proxy
import java.net.UnknownServiceException

/** Whether the platform lets this app talk to a host without TLS: Android's network security policy; everywhere else, yes. */
internal fun interface CleartextPolicy {
    fun permits(host: String): Boolean
}

/** The system asks for a proxy to reach this host, and the HTTP client has none. Nothing was sent. */
internal class ProxyNotCarried(
    host: String,
) : IOException(
        "not sent: the proxy selector asks for a proxy to reach $host, and the HTTP client connects directly; " +
            "the app can use its OkHttp client without over() for calls that must go by a proxy",
    )

/**
 * What is asked before each request leaves, the ones a redirect makes included: may it go to [url] at all, and directly. OkHttp asks the
 * same as it plans a connection, and refuses with the same exceptions.
 */
internal class RouteCheck(
    private val schemes: Schemes,
    private val protocols: List<Protocol>,
    private val cleartext: CleartextPolicy,
) {
    fun verify(
        url: HttpUrl,
        chain: Interceptor.Chain,
    ) {
        if (url.isHttps) secure() else plain(url.host)
        // A proxy that is set is `DIRECT` here (CarriedSettings): then the selector is not asked.
        if (chain.proxy == null && isOnlyByProxy(url, chain)) throw ProxyNotCarried(url.host)
    }

    private fun secure() {
        if (schemes == Schemes.HttpOnly) throw UnknownServiceException("CLEARTEXT-only client")
        if (Protocol.H2_PRIOR_KNOWLEDGE in protocols) throw UnknownServiceException("H2_PRIOR_KNOWLEDGE cannot be used with HTTPS")
    }

    private fun plain(host: String) {
        if (schemes == Schemes.HttpsOnly) throw UnknownServiceException("CLEARTEXT communication not enabled for client")
        if (!cleartext.permits(host)) {
            throw UnknownServiceException("CLEARTEXT communication to $host not permitted by network security policy")
        }
    }

    /** The selector names proxies and not that a direct connection will do as well. */
    private fun isOnlyByProxy(
        url: HttpUrl,
        chain: Interceptor.Chain,
    ): Boolean {
        val answers = chain.proxySelector.select(url.toUri()).orEmpty()
        return answers.isNotEmpty() && answers.none { it.type() == Proxy.Type.DIRECT }
    }
}

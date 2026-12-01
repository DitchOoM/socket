package com.ditchoom.socket.webtransport

import com.ditchoom.socket.http3.WebTransportConnect
import com.ditchoom.socket.http3.WebTransportRefusal

/**
 * The jvm/android/native WebTransport provider, over socket-http3. This release carries HTTP/3 without
 * WebTransport: socket-http3 answers every session with [WebTransportConnect.Refused], so [connect] and
 * [connectMultiplexed] check the URL and raise [WebTransportException] with the refusal's neutral failure,
 * dialing nothing.
 */
internal class Http3WebTransportSupport : WebTransportSupport.Multiplexed {
    override suspend fun connect(
        url: String,
        options: WebTransportOptions,
    ): WebTransportSession = connectInternal(url, Http3WebTransportConfig())

    override suspend fun connectMultiplexed(
        url: String,
        options: WebTransportOptions,
    ): MultiplexedWebTransport = connectMultiplexedInternal(url, Http3WebTransportConfig())

    /** Both [connect] overloads land here. */
    @Suppress("UNUSED_PARAMETER")
    internal fun connectInternal(
        url: String,
        config: Http3WebTransportConfig,
    ): WebTransportSession = throw refused(url)

    /** Both [connectMultiplexed] overloads land here. */
    @Suppress("UNUSED_PARAMETER")
    internal fun connectMultiplexedInternal(
        url: String,
        config: Http3WebTransportConfig,
    ): MultiplexedWebTransport = throw refused(url)

    private fun refused(url: String): WebTransportException {
        requireWebTransportUrl(url)
        val answer: WebTransportConnect = WebTransportConnect.Refused(WebTransportRefusal.NotInThisRelease)
        return WebTransportException(answer.toNeutralFailure())
    }
}

/** The neutral failure a socket-http3 WebTransport answer is raised as. */
internal fun WebTransportConnect.toNeutralFailure(): WebTransportFailure =
    when (this) {
        is WebTransportConnect.Refused ->
            when (refusal) {
                WebTransportRefusal.NotInThisRelease -> WebTransportFailure.NotEnabledLocally
            }
    }

/** jvm/android/native: WebTransport over socket-http3. */
actual fun webTransportSupport(): WebTransportSupport = Http3WebTransportSupport()

/** WebTransport requires an `https://` URL with an authority (draft-ietf-webtrans-http3 §3). */
private fun requireWebTransportUrl(url: String) {
    val scheme = "https://"
    if (!url.startsWith(scheme) || url.length == scheme.length || url[scheme.length] == '/') {
        throw IllegalArgumentException("WebTransport URL must be https://host[:port]/path, got: $url")
    }
}

@file:OptIn(InternalSocketApi::class, InternalQuicApi::class)

package com.ditchoom.webtransport

import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportConnectFailure
import com.ditchoom.http.h3.webtransport.WebTransportDatagramDelivery
import com.ditchoom.http.h3.webtransport.WebTransportRefusal
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.CertificateHash
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.http.Origin

/**
 * The jvm/android/native dial: an HTTP/3 connection on the owner, then one session on it, the session the connection's own. The
 * connection ends with the owner, or at the end of a block form, and a graceful end asks the session to wind down and waits for it.
 *
 * It dials with [Quiche], the one engine, until WebTransport takes its engine at the call site (rename list C5); that is why
 * this source set depends on `:quic-quiche`.
 */
internal actual suspend fun ConnectionScope.dialWebTransport(
    url: String,
    options: WebTransportOptions,
    config: TransportConfig,
    onThrow: OnThrow,
): Outcome<DialedWebTransport> = dialOverHttp3(url, options.toQuicOptions(), config, onThrow)

internal suspend fun ConnectionScope.dialOverHttp3(
    url: String,
    quicOptions: QuicOptions,
    config: TransportConfig,
    onThrow: OnThrow,
): Outcome<DialedWebTransport> =
    when (val parsed = parseWebTransportUrl(url)) {
        is ParsedUrl.Invalid -> Outcome.failed(WebTransportRejected(WebTransportFailure.InvalidUrl(url, parsed.problem)))
        is ParsedUrl.Valid -> {
            val target = parsed.target
            connectHttp3(Quiche, Origin.Https(target.host, target.port), quicOptions, config, onThrow, webTransport = WebTransportUse.On())
                .fold({ connection -> connection.sessionTo(target) }, { Outcome.failed(it) })
        }
    }

/** The one session on [this] connection to [target]; a connection that made none is closed, so it does not wait on its owner for nothing. */
private suspend fun Http3Connection.sessionTo(target: WebTransportTarget): Outcome<DialedWebTransport> {
    val request = WebTransportRequest(authority = target.authority, path = target.path, datagrams = WebTransportDatagramDelivery.Queued)
    return when (val connected = connectWebTransport(request)) {
        is WebTransportConnect.Established -> Outcome.ok(DialedWebTransport(NativeWebTransportSession(connected.value)) { close(it) })
        is WebTransportConnect.Refused -> notConnected(WebTransportRejected(connected.refusal.toNeutralFailure()))
        is WebTransportConnect.Failed -> notConnected(WebTransportRejected(connected.failure.toNeutralFailure()))
        is WebTransportConnect.Intercepted -> Outcome.failed(connected.failure).also { close(Shutdown.Graceful()) }
    }
}

private suspend fun Http3Connection.notConnected(rejected: WebTransportRejected): Outcome<DialedWebTransport> {
    close(Shutdown.Graceful())
    return Outcome.failed(rejected)
}

/**
 * [connectWebTransport] with the native-only [config]: the full QUIC and TLS surface the browser has no business seeing (peer
 * verification, pinned trust anchors, transport parameters). `http3Main` only; the browser build never sees it.
 */
suspend fun ConnectionScope.connectWebTransport(
    url: String,
    native: Http3WebTransportConfig,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<WebTransportSession> =
    dialOverHttp3(url, native.quicOptions ?: QuicOptions.Default, config, onThrow).fold({ Outcome.ok(it.session) }, { Outcome.failed(it) })

/** [connectWebTransport] with the native-only [native] configuration, then [block] on the session; both end with it. */
suspend fun <R> ConnectionScope.connectWebTransport(
    url: String,
    native: Http3WebTransportConfig,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> = dialOverHttp3(url, native.quicOptions ?: QuicOptions.Default, config, onThrow).ran(onThrow, block)

/** [connectWebTransport] with the native-only [native] configuration and an owner of its own for [block]. */
suspend fun <R> connectWebTransport(
    url: String,
    native: Http3WebTransportConfig,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> = connectionScope(config, onThrow) { connectWebTransport(url, native, config, onThrow, block) }

/** [WebTransportOptions] as QUIC options: pinned leaf hashes become the QUIC options' own. */
private fun WebTransportOptions.toQuicOptions(): QuicOptions =
    if (serverCertificateHashes.isEmpty()) {
        QuicOptions.Default
    } else {
        QuicOptions.Default.withServerCertificateHashes(serverCertificateHashes.map { CertificateHash(it.value, it.algorithm) })
    }

internal fun WebTransportRefusal.toNeutralFailure(): WebTransportFailure =
    when (this) {
        WebTransportRefusal.NotEnabledLocally -> WebTransportFailure.NotEnabledLocally
        is WebTransportRefusal.PeerLacks -> WebTransportFailure.PeerDoesNotSupport
        is WebTransportRefusal.SessionLimit -> WebTransportFailure.SessionError("the connection's session limit is reached with $open open")
        WebTransportRefusal.ConnectionGoingAway -> WebTransportFailure.SessionError("the connection is going away")
        WebTransportRefusal.SettingsDeadlinePassed -> WebTransportFailure.SessionError("the peer's settings did not arrive in time")
        is WebTransportRefusal.SubprotocolUnencodable -> WebTransportFailure.SessionError("the subprotocol cannot be encoded: $name")
        is WebTransportRefusal.ConnectionEnded -> WebTransportFailure.SessionError("the connection ended: $end")
    }

internal fun WebTransportConnectFailure.toNeutralFailure(): WebTransportFailure =
    when (this) {
        is WebTransportConnectFailure.Rejected -> WebTransportFailure.ConnectRejected(status)
        is WebTransportConnectFailure.SubprotocolMismatch ->
            WebTransportFailure.SessionError(
                "the server answered a subprotocol not offered: $answered",
            )
        is WebTransportConnectFailure.StreamReset -> WebTransportFailure.SessionError("the CONNECT stream was reset with code $code")
        is WebTransportConnectFailure.MalformedResponse ->
            WebTransportFailure.SessionError(
                "the CONNECT response was malformed: $violation",
            )
        is WebTransportConnectFailure.PeerSessionLimit -> WebTransportFailure.PeerSessionLimit(attempts)
        WebTransportConnectFailure.DeadlinePassed -> WebTransportFailure.SessionError("the CONNECT response did not arrive in time")
        is WebTransportConnectFailure.ConnectionEnded -> WebTransportFailure.SessionError("the connection ended: $end")
    }

private class WebTransportTarget(
    val host: String,
    val port: Int,
    val authority: String,
    val path: String,
)

/** A WebTransport URL as parsed: the dial target, or what is wrong with it. */
private sealed interface ParsedUrl {
    class Valid(
        val target: WebTransportTarget,
    ) : ParsedUrl

    class Invalid(
        val problem: WebTransportUrlProblem,
    ) : ParsedUrl
}

/** A WebTransport URL is `https://host[:port]/path` (draft-ietf-webtrans-http3 §3): the dial target, the `:authority` as written, the path. */
private fun parseWebTransportUrl(url: String): ParsedUrl {
    val scheme = "https://"
    if (!url.startsWith(scheme)) return ParsedUrl.Invalid(WebTransportUrlProblem.NotHttps)
    val rest = url.substring(scheme.length)
    val slash = rest.indexOf('/')
    val authority = if (slash >= 0) rest.substring(0, slash) else rest
    val path = if (slash >= 0) rest.substring(slash) else "/"
    if (authority.isEmpty()) return ParsedUrl.Invalid(WebTransportUrlProblem.NoAuthority)
    val colon = authority.lastIndexOf(':')
    if (colon < 0 || authority.indexOf(']') > colon) return ParsedUrl.Valid(WebTransportTarget(authority, 443, authority, path))
    val port = authority.substring(colon + 1).toIntOrNull() ?: return ParsedUrl.Invalid(WebTransportUrlProblem.InvalidPort)
    return ParsedUrl.Valid(WebTransportTarget(authority.substring(0, colon), port, authority, path))
}

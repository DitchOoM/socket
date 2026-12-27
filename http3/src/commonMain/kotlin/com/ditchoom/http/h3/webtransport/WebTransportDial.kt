@file:OptIn(InternalSocketApi::class, InternalQuicApi::class, ExperimentalHttpApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Url
import com.ditchoom.http.h3.asHttp3End
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.trust.CertificateHash
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.webtransport.DialedWebTransport
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportOptions
import com.ditchoom.webtransport.WebTransportRejected
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.ran

/**
 * Opens a WebTransport session to [url] over HTTP/3 on [engine] and answers it, or why there is none: an HTTP/3 connection on this
 * owner, then one session on it, the session the connection's own. The session ends with the owner (a graceful end asks the peer to
 * wind it down with `WT_DRAIN_SESSION` and waits for the app to end it, within its limit). The connect is bounded by
 * [TransportConfig.connectTimeout]. [quicOptions] are the QUIC and TLS surface a browser has no business seeing (peer verification,
 * pinned trust anchors, transport parameters); the pinned leaf hashes of [options] are added to them. The browser's own `connectWebTransport`
 * is in the `webtransport` module.
 */
suspend fun ConnectionScope.connectWebTransport(
    engine: QuicEngine,
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<WebTransportSession> =
    dialOverHttp3(engine, url, options.on(quicOptions), config, onThrow).fold({ Outcome.ok(it.session) }, { Outcome.failed(it) })

/** [connectWebTransport] on this owner, then [block] with the session as its receiver; both end with it, as the block ends. */
suspend fun <R> ConnectionScope.connectWebTransport(
    engine: QuicEngine,
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> = dialOverHttp3(engine, url, options.on(quicOptions), config, onThrow).ran(onThrow, block)

/** [connectWebTransport] with an owner of its own for [block]: the session and its connection end when [block] does. */
suspend fun <R> connectWebTransport(
    engine: QuicEngine,
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> = connectionScope(config, onThrow) { connectWebTransport(engine, url, options, quicOptions, config, onThrow, block) }

private suspend fun ConnectionScope.dialOverHttp3(
    engine: QuicEngine,
    url: Url.Https,
    quicOptions: QuicOptions,
    config: TransportConfig,
    onThrow: OnThrow,
): Outcome<DialedWebTransport> =
    connectHttp3(engine, url.origin, quicOptions, config, onThrow, webTransport = WebTransportUse.On())
        .fold({ connection -> connection.sessionTo(url) }, { Outcome.failed(it) })

/** The one session on [this] connection to [target]; a connection that made none is closed, so it does not wait on its owner for nothing. */
private suspend fun Http3Connection.sessionTo(url: Url.Https): Outcome<DialedWebTransport> {
    val request =
        WebTransportRequest(authority = url.origin.authority, path = url.target.text, datagrams = WebTransportDatagramDelivery.Queued)
    return when (val connected = connectWebTransport(request)) {
        is WebTransportConnect.Established -> Outcome.ok(DialedWebTransport(NeutralWebTransportSession(connected.value)) { close(it) })
        is WebTransportConnect.Refused -> notConnected(WebTransportRejected(connected.refusal.toNeutralFailure()))
        is WebTransportConnect.Failed -> notConnected(WebTransportRejected(connected.failure.toNeutralFailure()))
        is WebTransportConnect.Intercepted -> Outcome.failed(connected.failure).also { close(Shutdown.Graceful()) }
    }
}

private suspend fun Http3Connection.notConnected(rejected: WebTransportRejected): Outcome<DialedWebTransport> {
    close(Shutdown.Graceful())
    return Outcome.failed(rejected)
}

/** [quicOptions] with the pinned leaf hashes of these options added as the QUIC options' own. */
private fun WebTransportOptions.on(quicOptions: QuicOptions): QuicOptions =
    if (serverCertificateHashes.isEmpty()) {
        quicOptions
    } else {
        quicOptions.withServerCertificateHashes(serverCertificateHashes.map { CertificateHash(it.value, it.algorithm) })
    }

internal fun WebTransportRefusal.toNeutralFailure(): WebTransportFailure =
    when (this) {
        WebTransportRefusal.NotEnabledLocally -> WebTransportFailure.NotEnabledLocally
        is WebTransportRefusal.PeerLacks -> WebTransportFailure.PeerDoesNotSupport
        is WebTransportRefusal.SessionLimit -> WebTransportFailure.SessionLimitReached(open)
        WebTransportRefusal.ConnectionGoingAway -> WebTransportFailure.ConnectionGoingAway
        WebTransportRefusal.SettingsDeadlinePassed -> WebTransportFailure.SettingsDeadlinePassed
        is WebTransportRefusal.SubprotocolUnencodable -> WebTransportFailure.SubprotocolUnencodable(name)
        is WebTransportRefusal.ConnectionEnded ->
            WebTransportFailure.ConnectionEnded(
                PlatformDetail.Text(end.toString()),
                end.asHttp3End().kind,
            )
    }

internal fun WebTransportConnectFailure.toNeutralFailure(): WebTransportFailure =
    when (this) {
        is WebTransportConnectFailure.Rejected -> WebTransportFailure.ConnectRejected(status.code)
        is WebTransportConnectFailure.SubprotocolMismatch ->
            WebTransportFailure.SubprotocolMismatch(answered)
        is WebTransportConnectFailure.StreamReset -> WebTransportFailure.ConnectStreamReset(code)
        is WebTransportConnectFailure.MalformedResponse ->
            WebTransportFailure.MalformedConnectResponse(PlatformDetail.Text(violation.toString()))
        is WebTransportConnectFailure.PeerSessionLimit -> WebTransportFailure.PeerSessionLimit(attempts)
        WebTransportConnectFailure.DeadlinePassed -> WebTransportFailure.ConnectDeadlinePassed
        is WebTransportConnectFailure.ConnectionEnded ->
            WebTransportFailure.ConnectionEnded(
                PlatformDetail.Text(end.toString()),
                end.asHttp3End().kind,
            )
    }

/** What this answer is to a caller who is told of it as a failure. */
internal val WebTransportConnect.NotEstablished.kind: FailureKind
    get() =
        when (this) {
            is WebTransportConnect.Refused -> refusal.toNeutralFailure().kind
            is WebTransportConnect.Failed -> failure.toNeutralFailure().kind
            is WebTransportConnect.Intercepted -> failure.kind
        }

package com.ditchoom.webtransport

import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.withHttp3Connection
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportConnectFailure
import com.ditchoom.http.h3.webtransport.WebTransportDatagramDelivery
import com.ditchoom.http.h3.webtransport.WebTransportRefusal
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.CertificateHash
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Untrusted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The jvm/android/native WebTransport provider, over http3. [connectMultiplexed] holds one HTTP/3 connection open under
 * a detached scope, which [MultiplexedWebTransport.close] ends, and opens each session on it; [connect] is one session
 * whose close also closes that connection.
 *
 * It dials with [Quiche], the one engine, until WebTransport takes its engine at the call site (rename list C5); that is why
 * this source set depends on `:quic-quiche`.
 */
internal class Http3WebTransportSupport : WebTransportSupport.Multiplexed {
    override suspend fun connect(
        url: String,
        options: WebTransportOptions,
    ): WebTransportSession = connectInternal(url, options.toNativeConfig())

    override suspend fun connectMultiplexed(
        url: String,
        options: WebTransportOptions,
    ): MultiplexedWebTransport = connectMultiplexedInternal(url, options.toNativeConfig())

    internal suspend fun connectInternal(
        url: String,
        config: Http3WebTransportConfig,
    ): WebTransportSession {
        val path = parseWebTransportUrl(url).path
        val held = connectMultiplexedInternal(url, config)
        return try {
            SingleSessionOverHeldConnection(held.openSession(path), held)
        } catch (thrown: Throwable) {
            held.close()
            throw thrown
        }
    }

    internal suspend fun connectMultiplexedInternal(
        url: String,
        config: Http3WebTransportConfig,
    ): MultiplexedWebTransport {
        val target = parseWebTransportUrl(url)
        val scope = CoroutineScope(SupervisorJob())
        val dialed = CompletableDeferred<Dialed>()
        scope.launch {
            try {
                withHttp3Connection(
                    Quiche,
                    hostname = target.host,
                    port = target.port,
                    quicOptions = config.quicOptions ?: QuicOptions.Default,
                    connectionOptions = config.connectionOptions,
                    webTransport = WebTransportUse.On(),
                ) {
                    dialed.complete(Dialed.Connected(this))
                    awaitCancellation()
                }.fold({ }, { dialed.complete(Dialed.NotConnected(it.toNeutralFailure())) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (thrown: Throwable) {
                dialed.complete(Dialed.NotConnected(WebTransportFailure.SessionError(thrown.message ?: "the connection failed")))
            }
        }
        val connection =
            try {
                dialed.await()
            } catch (cancelled: CancellationException) {
                scope.cancel()
                throw cancelled
            }
        return when (connection) {
            is Dialed.Connected -> MultiplexedHttp3WebTransport(connection.connection, target.authority, scope)
            is Dialed.NotConnected -> {
                scope.cancel()
                throw WebTransportException(connection.failure)
            }
        }
    }
}

/** What dialing the held connection came to. */
private sealed interface Dialed {
    class Connected(
        val connection: Http3Connection,
    ) : Dialed

    class NotConnected(
        val failure: WebTransportFailure,
    ) : Dialed
}

/** Why no connection was made, in the neutral failures: an untrusted certificate is a TLS failure, any other a session error. */
private fun Failure.toNeutralFailure(): WebTransportFailure =
    when (this) {
        is Untrusted -> WebTransportFailure.TlsHandshake(badCertificate = true, detail = toString())
        else -> WebTransportFailure.SessionError(toString())
    }

/** [WebTransportOptions] as the native configuration: pinned leaf hashes become the QUIC options' own. */
private fun WebTransportOptions.toNativeConfig(): Http3WebTransportConfig =
    if (serverCertificateHashes.isEmpty()) {
        Http3WebTransportConfig()
    } else {
        Http3WebTransportConfig(
            quicOptions =
                QuicOptions.Default.withServerCertificateHashes(
                    serverCertificateHashes.map { CertificateHash(it.value, it.algorithm) },
                ),
        )
    }

/** A held HTTP/3 connection backing many sessions; each [openSession] is one CONNECT on it, and its session outlives the call. */
@OptIn(InternalSocketApi::class)
private class MultiplexedHttp3WebTransport(
    private val connection: Http3Connection,
    private val authority: String,
    private val scope: CoroutineScope,
) : MultiplexedWebTransport {
    override suspend fun openSession(
        path: String,
        options: WebTransportOptions,
    ): WebTransportSession {
        val request = WebTransportRequest(authority = authority, path = path, datagrams = WebTransportDatagramDelivery.Queued)
        return when (val connected = connection.connectWebTransport(request)) {
            is WebTransportConnect.Established -> NativeWebTransportSession(connected.value, scope)
            is WebTransportConnect.Refused -> throw WebTransportException(connected.refusal.toNeutralFailure())
            is WebTransportConnect.Failed -> throw WebTransportException(connected.failure.toNeutralFailure())
            is WebTransportConnect.Intercepted -> throw WebTransportException(
                WebTransportFailure.SessionError("an interceptor answered: ${connected.failure}"),
            )
        }
    }

    override suspend fun close() = scope.cancel()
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

/** jvm/android/native: real QUIC on the classpath, so WebTransport is multiplexed-capable. */
actual fun webTransportSupport(): WebTransportSupport = Http3WebTransportSupport()

/** A [connect]-returned session: closing it also closes the connection it was opened on. */
private class SingleSessionOverHeldConnection(
    private val delegate: WebTransportSession,
    private val owner: MultiplexedWebTransport,
) : WebTransportSession by delegate {
    override suspend fun close(
        code: UInt,
        reason: String,
    ) {
        try {
            delegate.close(code, reason)
        } finally {
            owner.close()
        }
    }
}

private class WebTransportTarget(
    val host: String,
    val port: Int,
    val authority: String,
    val path: String,
)

/** A WebTransport URL is `https://host[:port]/path` (draft-ietf-webtrans-http3 §3): the dial target, the `:authority` as written, the path. */
private fun parseWebTransportUrl(url: String): WebTransportTarget {
    val scheme = "https://"
    require(url.startsWith(scheme)) { "WebTransport URL must be https://host[:port]/path, got: $url" }
    val rest = url.substring(scheme.length)
    val slash = rest.indexOf('/')
    val authority = if (slash >= 0) rest.substring(0, slash) else rest
    val path = if (slash >= 0) rest.substring(slash) else "/"
    require(authority.isNotEmpty()) { "WebTransport URL has no authority: $url" }
    val colon = authority.lastIndexOf(':')
    return if (colon >= 0 && authority.indexOf(']') < colon) {
        val port = requireNotNull(authority.substring(colon + 1).toIntOrNull()) { "WebTransport URL has an invalid port: $url" }
        WebTransportTarget(authority.substring(0, colon), port, authority, path)
    } else {
        WebTransportTarget(authority, 443, authority, path)
    }
}

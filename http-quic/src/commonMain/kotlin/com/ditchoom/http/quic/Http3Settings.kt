package com.ditchoom.http.quic

import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.TlsDemand
import com.ditchoom.http.TlsNotPossible
import com.ditchoom.http.Versions
import com.ditchoom.http.client.ConnectorOf
import com.ditchoom.http.client.HttpSettingOutOfRange
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientIdentity
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicEngine
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.showsAClientCertificate
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.CertificateCheck

/**
 * These settings with HTTP/3 over [engine]: the client tries HTTP/3 first and falls back to HTTP/2 or HTTP/1.1 by itself. The engine travels with
 * the choice, so there is no way to ask for HTTP/3 and not have it. A call can still say HTTP/1.1 or HTTP/2 only with
 * `HttpRequest.withVersions(Versions.Auto)`. The connections belong to the client's owner and dial with its transport config, so a dial check set
 * on it holds for HTTP/3 too. Only `https` origins can use it: there is no HTTP/3 without TLS.
 *
 * How each origin's server is checked is what [HttpSettings.withTls] says, for every origin or for one, whichever of the two is called first. An
 * origin that is shown a client certificate goes over TCP for now ([com.ditchoom.http.TlsNotPossible]).
 *
 * Where there is no QUIC engine to pass (the browser, Node), the compiler says so: there is nothing to give this.
 *
 * @throws HttpSettingOutOfRange when [options] have a certificate check or client identity of their own. Set these on [HttpSettings.withTls].
 */
@ExperimentalHttpApi
public fun HttpSettings.withHttp3(
    engine: QuicEngine,
    options: QuicClientOptions = QuicClientOptions.Default,
): HttpSettings = dialing(engine, options).withVersions(Versions.Http3First)

/**
 * As [withHttp3], but every call goes over HTTP/3 and none falls back: a server that cannot be reached over QUIC is `NotSent`, and so is one whose
 * [HttpSettings.withTls] has a client certificate.
 *
 * @throws HttpSettingOutOfRange when [options] have a certificate check or client identity of their own, as [withHttp3].
 */
@ExperimentalHttpApi
public fun HttpSettings.withHttp3Only(
    engine: QuicEngine,
    options: QuicClientOptions = QuicClientOptions.Default,
): HttpSettings = dialing(engine, options).withVersions(Versions.Only(HttpVersion.Http3))

@OptIn(ExperimentalHttpApi::class, InternalHttpApi::class, InternalQuicApi::class)
private fun HttpSettings.dialing(
    engine: QuicEngine,
    options: QuicClientOptions,
): HttpSettings {
    if (options.certificateCheck != CertificateCheck.Required.Default) {
        throw HttpSettingOutOfRange(
            "QuicClientOptions.certificateCheck of withHttp3",
            "${options.certificateCheck}",
            "none of its own: HttpSettings.withTls says how a server is checked, over every version",
        )
    }
    if (options.clientIdentity is QuicClientIdentity.Presents) {
        throw HttpSettingOutOfRange(
            "QuicClientOptions.clientIdentity of withHttp3",
            "a client identity",
            "none of its own: HttpSettings.withTls says which client certificate to present",
        )
    }
    return withConnector(
        ConnectorOf(HttpVersion.Http3) { owner, config, tls ->
            WithoutClientCertificate(Http3Connector(owner, engine, options, config) { origin -> tls(origin).certificateCheck }, tls)
        },
    )
}

/** [http3] for the origins it can show the client to: one that asks for a client certificate is not dialled over QUIC. */
@OptIn(ExperimentalHttpApi::class, InternalHttpApi::class, InternalSocketApi::class)
private class WithoutClientCertificate(
    private val http3: ClientConnector,
    private val tls: (Origin.Https) -> TlsConfig,
) : ClientConnector by http3 {
    override suspend fun connect(origin: Origin): Outcome<ClientConnection, RequestNotSent> =
        if (origin is Origin.Https && tls(origin).showsAClientCertificate) {
            Outcome.failed(TlsNotPossible(TlsDemand.ClientCertificate))
        } else {
            http3.connect(origin)
        }
}

package com.ditchoom.http.quic

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.TlsDemand
import com.ditchoom.http.Versions
import com.ditchoom.http.client.ConnectorOf
import com.ditchoom.http.client.HttpSettingOutOfRange
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.OriginTls
import com.ditchoom.http.client.OwnCheck
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.http.h3.client.Http3OriginCheck
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientIdentity
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.tcp.TlsAsked
import com.ditchoom.tcp.asked
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.InternalSocketApi

/**
 * These settings with HTTP/3 over [engine]: the client tries HTTP/3 first and falls back to HTTP/2 or HTTP/1.1 by itself. The engine travels with
 * the choice, so there is no way to ask for HTTP/3 and not have it. A call can still say HTTP/1.1 or HTTP/2 only with
 * `HttpRequest.withVersions(Versions.Auto)`. The connections belong to the client's owner and dial with its transport config, so a dial check set
 * on it holds for HTTP/3 too. Only `https` origins can use it: there is no HTTP/3 without TLS.
 *
 * How each origin's server is checked is what [HttpSettings.withTls] says, for every origin or for one, whichever of the two is called first. What
 * QUIC cannot do makes that origin go over TCP ([com.ditchoom.http.TlsNotPossible]). A check that only QUIC can make is [withHttp3Check]'s.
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
 * [HttpSettings.withTls] asks for what QUIC cannot do.
 *
 * @throws HttpSettingOutOfRange when [options] have a certificate check or client identity of their own, as [withHttp3].
 */
@ExperimentalHttpApi
public fun HttpSettings.withHttp3Only(
    engine: QuicEngine,
    options: QuicClientOptions = QuicClientOptions.Default,
): HttpSettings = dialing(engine, options).withVersions(Versions.Only(HttpVersion.Http3))

/**
 * These settings checking the server of every `https` origin with [check], except those given their own: an authority of the app's, a pin, a
 * verifier. TCP cannot make such a check, so these origins are reached over HTTP/3 alone, and a call that finds no way there is `NotSent`: no
 * network that keeps QUIC back brings the client to a server checked in another way.
 *
 * It takes the place of what [HttpSettings.withTls] said for them, and `withTls` the place of this: the last word is the only one.
 */
@ExperimentalHttpApi
@OptIn(InternalHttpApi::class)
public fun HttpSettings.withHttp3Check(check: QuicCertificateCheck): HttpSettings = withTls(OriginTls.Http3Alone(QuicCheck(check)))

/** [withHttp3Check] for [origin] alone. */
@ExperimentalHttpApi
@OptIn(InternalHttpApi::class)
public fun HttpSettings.withHttp3Check(
    origin: Origin.Https,
    check: QuicCertificateCheck,
): HttpSettings = withTls(origin, OriginTls.Http3Alone(QuicCheck(check)))

@OptIn(ExperimentalHttpApi::class, InternalHttpApi::class, InternalQuicApi::class)
private fun HttpSettings.dialing(
    engine: QuicEngine,
    options: QuicClientOptions,
): HttpSettings {
    if (options.certificateCheck != QuicCertificateCheck.Required.Default) {
        throw HttpSettingOutOfRange(
            "QuicClientOptions.certificateCheck of withHttp3",
            "${options.certificateCheck}",
            "none of its own: HttpSettings.withTls says how a server is checked over every version, withHttp3Check over HTTP/3 alone",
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
            Http3Connector(owner, engine, options, config) { origin -> checkOf(tls(origin)) }
        },
    )
}

/** [QuicCertificateCheck] on its way through the client's settings. */
@OptIn(InternalHttpApi::class)
private class QuicCheck(
    val check: QuicCertificateCheck,
) : OwnCheck

/** What [tls] says, in QUIC's words: the same check, or none at all. */
@OptIn(ExperimentalHttpApi::class, InternalHttpApi::class, InternalSocketApi::class, InsecureTlsApi::class)
private fun checkOf(tls: OriginTls): Http3OriginCheck =
    when (tls) {
        is OriginTls.Config ->
            when (tls.config.asked()) {
                TlsAsked.ChainAndName -> Http3OriginCheck.By(QuicCertificateCheck.Required.Default)
                TlsAsked.Nothing -> Http3OriginCheck.By(QuicCertificateCheck.Skipped)
                TlsAsked.MoreOfTheServer -> Http3OriginCheck.NotPossible(TlsDemand.ServerCheck)
                TlsAsked.ChainWithAnyName -> Http3OriginCheck.NotPossible(TlsDemand.AnyName)
                TlsAsked.ClientCertificate -> Http3OriginCheck.NotPossible(TlsDemand.ClientCertificate)
            }
        is OriginTls.Http3Alone ->
            when (val own = tls.check) {
                is QuicCheck -> Http3OriginCheck.By(own.check)
                else -> Http3OriginCheck.NotPossible(TlsDemand.Http3Check)
            }
    }

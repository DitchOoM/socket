@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.http.h3.client

import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.Scheme
import com.ditchoom.http.TlsDemand
import com.ditchoom.http.TlsNotPossible
import com.ditchoom.http.Unsupported
import com.ditchoom.http.requestNotSent
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** How a connection of HTTP/3 to one origin checks its server. */
@InternalHttpApi
public sealed interface Http3OriginCheck {
    /** As [check] says. */
    @Value
    public class By(
        public val check: QuicCertificateCheck,
    ) : Http3OriginCheck

    /** Not at all: what the client's settings ask of the origin's TLS cannot be done over QUIC, so it is not dialled, for [why]. */
    @Value
    public class NotPossible(
        public val why: TlsDemand,
    ) : Http3OriginCheck
}

/** What `HttpSettings.withHttp3` installs: dials `https` origins with [engine] on connections that belong to [owner], the client's own. */
@ExperimentalHttpApi
@InternalHttpApi
public class Http3Connector(
    private val owner: ConnectionScope,
    private val engine: QuicEngine,
    private val options: QuicClientOptions,
    /** What the connect is bounded by: the owner's config unless the client chose a connect limit of its own. */
    private val config: TransportConfig = owner.config,
    /** What the client's settings say of each origin; [options]' own check where a connector is used without a client. */
    private val checks: (Origin.Https) -> Http3OriginCheck = { Http3OriginCheck.By(options.certificateCheck) },
) : ClientConnector {
    override val version: HttpVersion get() = HttpVersion.Http3

    override suspend fun connect(origin: Origin): Outcome<ClientConnection, RequestNotSent> =
        when (origin) {
            is Origin.Http -> Outcome.failed(Unsupported(HttpVersion.Http3))
            is Origin.Https ->
                when (val how = checks(origin)) {
                    is Http3OriginCheck.By -> connect(origin, options.withCertificateCheck(how.check))
                    is Http3OriginCheck.NotPossible -> Outcome.failed(TlsNotPossible(how.why))
                }
        }

    private suspend fun connect(
        origin: Origin.Https,
        options: QuicClientOptions,
    ): Outcome<ClientConnection, RequestNotSent> =
        owner.connectHttp3(engine, origin, options, config).fold(
            { connection ->
                val job = SupervisorJob()
                val scope = CoroutineScope(job + connection.link.connection.dispatcher + CoroutineName("h3-calls"))
                val lane = Http3Lane(connection, scope, Scheme.Https, options.flowControl.initialMaxStreamDataBidiLocal).watching()
                // The calls' own scope ends with the connection, once every call heard its last event.
                scope.launch {
                    val _ = lane.awaitEnd() // only the end matters here: how it ended is told to the calls and the observer
                    scope.cancel()
                }
                Outcome.ok<ClientConnection>(lane)
            },
            { Outcome.failed(requestNotSent(it)) },
        )
}

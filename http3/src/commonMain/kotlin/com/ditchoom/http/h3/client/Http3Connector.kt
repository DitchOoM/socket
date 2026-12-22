package com.ditchoom.http.h3.client

import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientConnector
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.http.Scheme
import com.ditchoom.http.Unsupported
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicOptions
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The HTTP/3 connector of the one HTTP client: it dials `https` origins over QUIC with [engine] and makes [ClientConnection]s of HTTP/3.
 * Install it with `HttpSettings.with(connector)`; the client uses it when the call's versions allow HTTP/3. The connections belong to
 * [owner] (its shutdown ends them); [Http3Connector] without an owner makes one of its own, which ends when the connections do.
 * A cleartext origin is [Unsupported]: there is no HTTP/3 without TLS.
 */
@InternalHttpApi
public fun ConnectionScope.Http3Connector(
    engine: QuicEngine,
    options: QuicOptions = QuicOptions.Default,
): Http3Connector = Http3Connector(this, engine, options)

/** [Http3Connector] on an owner of its own. */
@InternalHttpApi
public fun Http3Connector(
    engine: QuicEngine,
    options: QuicOptions = QuicOptions.Default,
): Http3Connector = Http3Connector(ConnectionScope(CoroutineScope(SupervisorJob())), engine, options)

/** What [Http3Connector] makes: dials with [engine] on connections that belong to [owner]. */
@InternalHttpApi
public class Http3Connector(
    private val owner: ConnectionScope,
    private val engine: QuicEngine,
    private val options: QuicOptions,
) : ClientConnector {
    override val version: HttpVersion get() = HttpVersion.Http3

    override suspend fun connect(origin: Origin): Outcome<ClientConnection> =
        when (origin) {
            is Origin.Http -> Outcome.failed(Unsupported(HttpVersion.Http3))
            is Origin.Https ->
                owner.connectHttp3(engine, origin, options).fold(
                    { connection ->
                        val job = SupervisorJob()
                        val scope = CoroutineScope(job + connection.link.connection.dispatcher + CoroutineName("h3-calls"))
                        val lane = Http3Lane(connection, scope, Scheme.Https).watching()
                        // The calls' own scope ends with the connection, once every call heard its last event.
                        scope.launch {
                            lane.awaitEnd()
                            scope.cancel()
                        }
                        Outcome.ok<ClientConnection>(lane)
                    },
                    { Outcome.failed(it) },
                )
        }
}

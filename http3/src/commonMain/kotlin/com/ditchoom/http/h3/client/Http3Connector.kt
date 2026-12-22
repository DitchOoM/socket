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

/** What `HttpSettings.withHttp3` installs: dials `https` origins with [engine] on connections that belong to [owner], the client's own. */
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

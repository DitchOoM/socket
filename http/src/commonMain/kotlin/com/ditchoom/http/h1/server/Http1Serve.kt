@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.EngineApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.h1.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.h2.server.Http2ServerOptions
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.http.serving.ServingExchange
import com.ditchoom.http.serving.ServingOptions
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.HandlerRunner

/** What one HTTP/1.1 server connection is told: the protocol's own bounds ([settings]), and what every version's server is ([serving]). */
internal class Http1ServedOptions(
    val settings: H1ServerSettings,
    val serving: ServingOptions,
) {
    companion object {
        /** [H1ServerSettings.Default], and the waits and pump of an HTTP/2 server. */
        val Default: Http1ServedOptions =
            with(Http2ServerOptions.Default) {
                Http1ServedOptions(H1ServerSettings.Default, ServingOptions(readPolicy, writePolicy, writeWait, dispatcher))
            }
    }
}

/**
 * Serves one already-accepted connection ([transport]) as the HTTP/1.1 server role, and answers once it ended: how it ended and how many
 * exchanges it left unanswered, or `ScopeEnded` when this owner began to end first. The connection belongs to this owner: its graceful end
 * lets the requests that were read finish, their last response saying `connection: close`, and ends an idle connection at once; its immediate
 * end cuts them.
 *
 * [onRequest] runs once per well-formed request, on this owner's [com.ditchoom.transport.TransportConfig.workers], one at a time and in the order of the requests, whose
 * responses must be in that order too (RFC 9112 section 9.3.2). A throw out of it is answered 500 when nothing of its response went out;
 * else the connection is cut, the one way HTTP/1.1 has to say that a response is not whole.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal suspend fun ConnectionScope.serveHttp1(
    transport: Transport,
    options: Http1ServedOptions = Http1ServedOptions.Default,
    onRequest: suspend ServerExchange.() -> Responded,
): Outcome<ServedConnection, Failure> {
    refusal()?.let { return Outcome.failed(it) }
    return Http1ServedCore(transport, options, onRequest, onThrow, HandlerRunner(config.workers)).serveOn(this)
}

/** The exchange an HTTP/1.1 handler is called with: every version's, and the place where its connection is handed over. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class Http1ServerExchange(
    val lane: Http1Lane,
) : ServingExchange(lane) {
    /**
     * Answers a request that may switch protocols with [head] (101 to an Upgrade, 2xx to a CONNECT): once it is written, [then] has every later
     * byte of the connection, whose owner still is this server's. [Responded.NotSent] when the request cannot switch.
     */
    suspend fun switchTo(
        head: ResponseHead,
        then: Machine,
    ): Responded {
        if (!lane.answer(head, SwitchTo(then))) return Responded.AlreadyAnswered(lane.responded.await())
        return lane.responded.await()
    }

    override fun toString(): String = "Http1ServerExchange(${lane.exchange})"
}

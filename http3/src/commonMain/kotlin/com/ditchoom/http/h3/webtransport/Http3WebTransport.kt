@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalSocketApi::class, EngineApi::class, InternalIoApi::class, InternalQuicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Url
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.io.Begins
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Holding
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.ownWork
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicOptions
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.DialedWebTransport
import com.ditchoom.webtransport.WebTransportEngine
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportOptions
import com.ditchoom.webtransport.WebTransportRejected
import com.ditchoom.webtransport.holds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlin.time.Duration

/** What a WebTransport client over HTTP/3 can say that a browser's page cannot. Built from [Default] with one `with…` per field. */
@ExperimentalIoApi
@Value
public class Http3WebTransportOptions private constructor(
    /** The QUIC and TLS surface: peer verification, pinned trust anchors, transport parameters. The hashes of [WebTransportOptions.serverCertificateHashes] are added. */
    public val quic: QuicOptions,
    /** Extra fields of the session's request, an `Authorization` say. A Host among them is not sent: the URL's host is. */
    public val headers: Fields,
    /**
     * How long the server's answer may take once the request was sent, in all: fifteen seconds by default. Past it the connect answers
     * [WebTransportFailure.ConnectDeadlinePassed]. [Deadline.UntilClosed] waits for as long as the connection is open.
     */
    public val answerWait: Deadline,
    /** What the session's connection holds for it. */
    public val limits: WebTransportLimits,
) {
    /** These options with [quic] as the connection's. */
    public fun withQuic(quic: QuicOptions): Http3WebTransportOptions = Http3WebTransportOptions(quic, headers, answerWait, limits)

    /** These options sending [headers] with the session's request. */
    public fun withHeaders(headers: Fields): Http3WebTransportOptions = Http3WebTransportOptions(quic, headers, answerWait, limits)

    /** These options waiting [answerWait] for the server's answer. */
    public fun withAnswerWait(answerWait: Deadline): Http3WebTransportOptions = Http3WebTransportOptions(quic, headers, answerWait, limits)

    /** These options holding a session within [limits]. */
    public fun withLimits(limits: WebTransportLimits): Http3WebTransportOptions =
        Http3WebTransportOptions(quic, headers, answerWait, limits)

    public companion object {
        /** QUIC's defaults, no extra fields, fifteen seconds, the default limits. */
        public val Default: Http3WebTransportOptions =
            Http3WebTransportOptions(QuicOptions.Default, Fields.Empty, Deadline.Within(PROTOCOL_WAIT), WebTransportLimits.Default)
    }
}

/**
 * WebTransport over HTTP/3 on a QUIC [engine], for [com.ditchoom.webtransport.connectWebTransport]: each session gets a connection of its own,
 * which the owner has too. A graceful end of the owner asks for the session to be wound down (`WT_DRAIN_SESSION`) and waits, within its
 * limit, for a side to end it.
 *
 * ```
 * connectWebTransport(Http3WebTransport(Quiche), Url.Https("https://example.com/chat")) { … }
 * ```
 *
 * Several sessions on one connection open with [webTransportEngine] of a connection the app holds.
 */
@ExperimentalIoApi
public class Http3WebTransport(
    private val engine: QuicEngine,
    private val options: Http3WebTransportOptions = Http3WebTransportOptions.Default,
) : WebTransportEngine {
    @InternalSocketApi
    override suspend fun dial(
        owner: ConnectionScope,
        url: Url.Https,
        options: WebTransportOptions,
        config: TransportConfig,
        onThrow: OnThrow,
    ): Outcome<DialedWebTransport> =
        // A dial whose caller leaves while the server has not answered takes its connection with it.
        heldUntilReturned(release = { val _ = it.close(Shutdown.Immediate) }) { hold: Holding<Http3Connection> ->
            owner
                .connectHttp3(
                    engine,
                    url.origin,
                    options.on(this.options.quic),
                    config,
                    onThrow,
                    webTransport = WebTransportUse.On(this.options.limits),
                ).fold(
                    { connection ->
                        hold(connection)
                        connection.sessionTo(url, options, this.options).fold(
                            { session -> Outcome.ok(session.on(connection)) },
                            // A connection that made no session is closed, so it does not wait on its owner for nothing.
                            { Outcome.failed(it).also { val _ = connection.close(Shutdown.Graceful()) } },
                        )
                    },
                    { Outcome.failed(it) },
                )
        }

    // [connection] is the session's: it goes when the session has ended, whoever ended it, the peer was told, and nothing of it is left to read.
    private fun Http3WebTransportSession.on(connection: Http3Connection): DialedWebTransport {
        CoroutineScope(SupervisorJob() + ownWork).startOwed(
            begins = Begins.Always,
            work = {
                core.awaitLeft()
                val _ = connection.close(Shutdown.Graceful())
            },
        ) { } // Nobody waits for it.
        return DialedWebTransport(this, core::cut) { val _ = connection.close(it) }
    }

    override fun toString(): String = "Http3WebTransport($engine)"
}

/**
 * This connection as the engine that opens sessions on it, for an app that wants several on one: the connection was made with
 * [WebTransportUse.On] and stays its owner's, and each session belongs to the owner it was opened on. The host of a session's URL is what the server is
 * asked for; who the server is was settled when the connection was made, so pinned hashes in the options are refused
 * ([WebTransportFailure.PinsAfterTheHandshake]), and the connect's config has nothing left to say.
 */
@ExperimentalHttpApi
public fun Http3Connection.webTransportEngine(): WebTransportEngine = HeldHttp3WebTransport(this)

private class HeldHttp3WebTransport(
    private val connection: Http3Connection,
) : WebTransportEngine {
    @InternalSocketApi
    override suspend fun dial(
        owner: ConnectionScope,
        url: Url.Https,
        options: WebTransportOptions,
        config: TransportConfig,
        onThrow: OnThrow,
    ): Outcome<DialedWebTransport> {
        if (options.serverCertificateHashes.isNotEmpty()) {
            return Outcome.failed(WebTransportRejected(WebTransportFailure.PinsAfterTheHandshake))
        }
        owner.refusal()?.let { return Outcome.failed(it) }
        return connection.sessionTo(url, options, Http3WebTransportOptions.Default).fold(
            { session ->
                owner.holds(session, OwnedHttp3Session(session, LinkNames.next("webtransport"), onThrow), session.core::cut)
            },
            { Outcome.failed(it) },
        )
    }

    override fun toString(): String = "HeldHttp3WebTransport($connection)"
}

/** A session on a connection that is somebody else's, as the session's owner holds it. */
private class OwnedHttp3Session(
    private val session: Http3WebTransportSession,
    override val at: Where.Link,
    override val onThrow: OnThrow,
) : Owned {
    /**
     * Asks for the session to be wound down and waits for its end; the owner cancels the wait at its limit.
     *
     * It answers [OwnedEnd.Clean] whichever way the session ended, on purpose. The ask's answer is a failure only when the session had ended
     * already, and the end ([awaitEnd]) is the session's own word, which the app that holds the session reads there; neither is anything the
     * owner left undelivered. What a session owed at its end is not the session's to list: the streams it found open are reset with
     * WT_SESSION_GONE by design, their bytes owed are counted by QUIC's own `QuicUnfinished` for the connection, and a session that a
     * connection's end cut short is listed by that connection's `WebTransportUnfinished`. Listing the session again here would count it twice.
     */
    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        session.core.askDrain().let { }
        val _ = session.awaitEnd()
        return OwnedEnd.Clean
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        session.close().let { }
        return OwnedEnd.Clean
    }
}

/** One session on [this] connection to [url], or why there is none. */
private suspend fun Http3Connection.sessionTo(
    url: Url.Https,
    options: WebTransportOptions,
    http3: Http3WebTransportOptions,
): Outcome<Http3WebTransportSession> =
    connectWebTransport(
        WebTransportRequest(
            authority = url.origin.authority,
            path = url.target.text,
            subprotocols = options.subprotocols,
            headers = http3.headers,
            answerWait = http3.answerWait,
        ),
    )

/** [quicOptions] with the pinned leaf hashes of these options added to its own: a leaf that matches any of them is accepted. */
internal fun WebTransportOptions.on(quicOptions: QuicOptions): QuicOptions =
    if (serverCertificateHashes.isEmpty()) {
        quicOptions
    } else {
        quicOptions.withServerCertificateHashes((quicOptions.serverCertificateHashes + serverCertificateHashes).distinct())
    }

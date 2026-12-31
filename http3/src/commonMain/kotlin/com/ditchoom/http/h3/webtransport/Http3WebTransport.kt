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
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerRoots
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InsecureTlsApi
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
import com.ditchoom.webtransport.WebTransportSessionCut
import com.ditchoom.webtransport.holds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlin.time.Duration

/** What a WebTransport client over HTTP/3 can say that a browser's page cannot. Built from [Default] with one `with…` per field. */
@ExperimentalIoApi
@Value
public class Http3WebTransportOptions private constructor(
    /** The QUIC and TLS surface: peer verification, pinned trust anchors, transport parameters. The hashes of [WebTransportOptions.serverCertificateHashes] are added. */
    public val quic: QuicClientOptions,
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
    public fun withQuic(quic: QuicClientOptions): Http3WebTransportOptions = Http3WebTransportOptions(quic, headers, answerWait, limits)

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
            Http3WebTransportOptions(QuicClientOptions.Default, Fields.Empty, Deadline.Within(PROTOCOL_WAIT), WebTransportLimits.Default)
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
    ): Outcome<DialedWebTransport, Failure> =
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

    // [connection] is the session's: it goes when the session has ended, whoever ended it, the peer was told, and nothing of it is left to read;
    // within what the session's own graceful end left of the limit they share.
    private fun Http3WebTransportSession.on(connection: Http3Connection): DialedWebTransport {
        CoroutineScope(SupervisorJob() + ownWork).startOwed(
            begins = Begins.Always,
            work = {
                core.awaitLeft()
                val _ = connection.close(Shutdown.Graceful(core.goodbyeWithin(Shutdown.DEFAULT_WITHIN)))
            },
        ) { } // Nobody waits for it.
        return DialedWebTransport(
            this,
            finish = {
                core.finish(it)
                val _ = connection.close(Shutdown.Graceful(core.goodbyeWithin(Shutdown.DEFAULT_WITHIN)))
            },
            cut = {
                core.cut(it)
                val _ = connection.close(Shutdown.Immediate)
            },
        )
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
    ): Outcome<DialedWebTransport, Failure> {
        if (options.serverCertificateHashes.isNotEmpty()) {
            return Outcome.failed(WebTransportRejected(WebTransportFailure.PinsAfterTheHandshake))
        }
        owner.refusal()?.let { return Outcome.failed(it) }
        return connection.sessionTo(url, options, Http3WebTransportOptions.Default).fold(
            { session ->
                owner.holds(
                    session,
                    OwnedHttp3Session(session, LinkNames.next("webtransport"), onThrow),
                    session.core::finish,
                    session.core::cut,
                )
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
     * Asks for the session to be wound down and waits for its end; the owner cancels the wait at its limit. A session that either side closed
     * is clean. One that the peer reset, that was lost with its connection, or that was given up because the ask itself could not be written, was
     * not wound down, and is told ([WebTransportSessionCut]): the connection is somebody else's, and so is the report of its end. A connection
     * that its own side closed is told by that close.
     */
    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        session.core.askDrain().let { }
        return leftBy(session.core.awaitOver())
    }

    /** Closes the session. One that was still running then was cut, by the limit of the graceful end or because the owner asked for it. */
    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd =
        when (val settled = session.core.closeNow()) {
            Settled.Won -> unfinished(why)
            is Settled.Lost -> leftBy(settled.over)
        }

    private fun leftBy(over: SessionOver): OwnedEnd =
        when (val left = over.leftAs) {
            SessionLeftAs.InOrder -> OwnedEnd.Clean
            is SessionLeftAs.CutShort -> unfinished(left.why)
        }

    // The bytes of its streams are the connection's to count: it goes on, and lists at its own end what was cut and never acknowledged.
    private fun unfinished(why: UnfinishedWhy): OwnedEnd = OwnedEnd.of(WebTransportSessionCut(at, why))
}

/** One session on [this] connection to [url], or why there is none. */
private suspend fun Http3Connection.sessionTo(
    url: Url.Https,
    options: WebTransportOptions,
    http3: Http3WebTransportOptions,
): Outcome<Http3WebTransportSession, Failure> =
    connectWebTransport(
        WebTransportRequest(
            authority = url.origin.authority,
            path = url.target.text,
            protocols = options.protocols,
            headers = http3.headers,
            answerWait = http3.answerWait,
        ),
    )

/**
 * [quicOptions] checking the hashes these options name, as W3C's `serverCertificateHashes` are: with the system's roots, or no check but the
 * app's own verifiers, the hashes alone decide. A QUIC check with pins of its own accepts these beside them, and one with roots the app chose
 * checks its chain as well.
 */
internal fun WebTransportOptions.on(quicOptions: QuicClientOptions): QuicClientOptions =
    when (val made = LeafPins.AnyOf.of(serverCertificateHashes)) {
        LeafPins.AnyOf.Made.Empty -> quicOptions
        is LeafPins.AnyOf.Made.Ok -> quicOptions.withCertificateCheck(quicOptions.certificateCheck.pinning(made.pins))
    }

@OptIn(InsecureTlsApi::class)
private fun QuicCertificateCheck.pinning(session: LeafPins.AnyOf): QuicCertificateCheck =
    when (this) {
        QuicCertificateCheck.Skipped -> QuicCertificateCheck.PinnedOnly.of(session)
        is QuicCertificateCheck.VerifiersOnly -> QuicCertificateCheck.PinnedOnly.of(session).withVerifiers(verifiers)
        is QuicCertificateCheck.PinnedOnly -> QuicCertificateCheck.PinnedOnly.of(pins.plus(session.hashes)).withVerifiers(verifiers)
        is QuicCertificateCheck.Required ->
            when (val own = pins) {
                is LeafPins.AnyOf -> withPins(own.plus(session.hashes))
                LeafPins.None ->
                    when (roots) {
                        ServerRoots.System -> QuicCertificateCheck.PinnedOnly.of(session).withVerifiers(verifiers)
                        is ServerRoots.Anchors -> withPins(session)
                    }
            }
    }
